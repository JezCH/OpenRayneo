#!/usr/bin/env node
// Manual, zero-model batch integration. Never merges main or closes source PRs.
// Requires Node 20+, Git, authenticated GitHub CLI with --paginate --slurp.
import { execFileSync, spawnSync } from "node:child_process";
import { readFileSync, writeFileSync, existsSync } from "node:fs";
import { resolve } from "node:path";
import { createHash } from "node:crypto";
function fail(message){throw new Error(message)}

function candidatePin(body){
  const lines=(body??"").split(/\r?\n/).map(line=>line.trim()).filter(line=>line.startsWith("Candidate:"));
  if(lines.length!==1)return null;
  const match=/^Candidate: ([a-f0-9]{40})$/.exec(lines[0]);
  return match?match[1]:null;
}

function assertFrozenCandidate(p){
  if(!p?.batch||p.state!=="open"||p.base!=="main")throw new Error("Invalid active integration PR");
  if(!p.frozenHead||p.frozenHead!==p.head)throw new Error("Frozen candidate mismatch #"+p.number+"; do not add work or reuse prior checks. Resolve a demonstrated blocker and explicitly re-freeze the exact head.");
}

function normalize(p){
  if(!Number.isSafeInteger(p.number)||p.number<1||!["open","closed"].includes(p.state)||!/^([a-f0-9]{40}|[a-f0-9]{64})$/.test(p.head?.sha??"")||typeof p.base?.ref!=="string")fail("Incomplete PR record: "+p.number);
  if(p.state==="open"&&p.merged_at)fail("Inconsistent PR state: "+p.number);
  // batch/* is the reserved integration namespace. A hand-written PR may omit
  // the HTML marker; it must still block a second candidate and require a pin.
  const batch=(p.body??"").includes("<!-- wearable-pr-batch:v1 -->")||
    (p.base.ref==="main"&&typeof p.head.ref==="string"&&p.head.ref.startsWith("batch/"));
  return {number:p.number,state:p.state,draft:!!p.draft,mergedAt:p.merged_at??null,head:p.head.sha,headRef:p.head.ref,base:p.base.ref,title:p.title??"",batch,frozenHead:candidatePin(p.body)};
}

function normalizePages(pages){
  if(!Array.isArray(pages)||!pages.length||pages.some(p=>!Array.isArray(p)))fail("Invalid paginated PR response");
  const list=pages.flat().map(normalize).sort((a,b)=>a.number-b.number);
  if(new Set(list.map(p=>p.number)).size!==list.length)fail("Duplicate PR across pages; refresh snapshot");
  return list;
}

function defaultDecision(p){
  if(p.mergedAt&&p.base==="main")return {action:"merged",reason:"GitHub records merge to main"};
  if(p.batch)return {action:"defer",reason:"Existing batch candidate; reconcile instead of recursively including"};
  if(p.state!=="open")return {action:"defer",reason:"Closed without confirmed merge to main; retain for disposition audit"};
  if(p.base!=="main")return {action:"defer",reason:"Non-main target; reconcile dependency before inclusion"};
  if(p.draft)return {action:"defer",reason:"Draft not ready; keep in next batch backlog"};
  return {action:"defer",reason:"Select a coherent explicit risk scope; independent review and CI still required"};
}

function makePlan(repo,main,prs){return {schema:1,repo,base:main,createdAt:new Date().toISOString(),approvedDeletions:[],approvedDraftHeads:[],rows:prs.map(p=>({...p,...defaultDecision(p)}))}}

function validatePlan(plan){
  if(plan.schema!==1||!/^[-\w.]+\/[-\w.]+$/.test(plan.repo??"")||!/^[a-f0-9]{40}$/.test(plan.base??"")||!Array.isArray(plan.rows))fail("Invalid batch plan");
  const deletions=plan.approvedDeletions??[];
  if(!Array.isArray(deletions)||deletions.some(p=>typeof p!=="string"||!p.length||p.includes("\0"))||new Set(deletions).size!==deletions.length)fail("Invalid explicit deletion scope");
  const drafts=plan.approvedDraftHeads??[];
  if(!Array.isArray(drafts)||drafts.some(p=>!p||!Number.isSafeInteger(p.number)||p.number<1||!/^[a-f0-9]{40}$/.test(p.head??""))||new Set(drafts.map(p=>p.number)).size!==drafts.length)fail("Invalid explicit draft scope");
  const draftHeads=new Map(drafts.map(p=>[p.number,p.head]));
  const ids=new Set();
  for(const p of plan.rows){
    if(!Number.isSafeInteger(p.number)||ids.has(p.number)||!/^[a-f0-9]{40}$/.test(p.head??""))fail("Invalid or duplicate plan row");
    ids.add(p.number);
    if(!["include","defer","merged","covered"].includes(p.action)||typeof p.reason!=="string"||!p.reason.trim())fail("Missing explicit disposition for #"+p.number);
    if((p.action==="merged")!==!!(p.mergedAt&&p.base==="main"))fail("Merged disposition does not match GitHub #"+p.number);
    if(p.action==="include"&&(p.state!=="open"||p.base!=="main"||p.batch||(p.draft&&draftHeads.get(p.number)!==p.head)))fail("Only open main sources; draft inclusion needs its explicitly approved exact head: #"+p.number);
  }
  const chosen=plan.rows.filter(p=>p.action==="include");
  for(const [number,head] of draftHeads)if(!chosen.some(p=>p.number===number&&p.draft&&p.head===head))fail("Stale or unused draft approval: #"+number);
  const selected=new Set(chosen.map(p=>p.number));
  for(const p of plan.rows.filter(p=>p.action==="covered"))if(!selected.has(p.coveredBy)||p.batch)fail("Covered PR needs an included source parent: #"+p.number);
  return chosen;
}

function identity(p){return [p.number,p.state,p.draft,p.mergedAt,p.head,p.headRef,p.base,p.batch,p.batch?(p.frozenHead??null):null]}

function snapshotDiff(plan,main,live,ignoreBatch=null){
  validatePlan(plan);
  const before=new Map(plan.rows.filter(p=>p.number!==ignoreBatch).map(p=>[p.number,p]));
  const after=new Map(live.filter(p=>p.number!==ignoreBatch).map(p=>[p.number,p]));
  const added=[],missing=[],changed=[];
  for(const [n,p] of after){if(!before.has(n))added.push(n);else if(JSON.stringify(identity(p))!==JSON.stringify(identity(before.get(n))))changed.push(n)}
  for(const n of before.keys())if(!after.has(n))missing.push(n);
  return {baseChanged:main!==plan.base,added,missing,changed};
}

// Only selected/covered inputs, the active batch, and main can invalidate a
// frozen candidate. New or changed deferred heads still need ancestry checks.
function classifyDrift(plan,main,live,ignoreBatch=null){
  const d=snapshotDiff(plan,main,live,ignoreBatch);
  const selected=new Set(plan.rows.filter(p=>p.action==="include"||p.action==="covered").map(p=>p.number));
  const prior=new Map(plan.rows.map(p=>[p.number,p]));
  const next=live.filter(p=>p.number!==ignoreBatch&&!selected.has(p.number)&&
    (!prior.has(p.number)||d.changed.includes(p.number)));
  const competingBatch=live.some(p=>p.number!==ignoreBatch&&p.batch&&p.state==="open");
  return {blocking:d.baseChanged||d.missing.length>0||d.changed.some(n=>selected.has(n))||competingBatch,
    drift:d,nextBacklog:next.map(p=>({number:p.number,head:p.head,state:p.state})),competingBatch};
}

function summary(plan){const out={total:plan.rows.length,merged:0,include:0,defer:0,covered:0,open:0,closedUnmerged:0};for(const p of plan.rows){out[p.action]++;if(p.state==="open")out.open++;if(p.state==="closed"&&!p.mergedAt)out.closedUnmerged++}return out}

function statusAfter(p,covered){if(p.mergedAt&&p.base==="main")return "MERGED_MAIN";if(covered)return p.state==="open"?"COVERED_OPEN":"COVERED_CLOSED";return p.state==="open"?"OPEN_UNMERGED":"CLOSED_UNMERGED"}


function run(bin,args,cwd=process.cwd()){
  return execFileSync(bin,args,{cwd,encoding:"utf8",maxBuffer:64*1024*1024,stdio:["ignore","pipe","inherit"]}).trim();
}
const gh=(...args)=>run("gh",args);
const git=(cwd,...args)=>run("git",args,cwd);
function mainSha(repo){return JSON.parse(gh("api","repos/"+repo+"/git/ref/heads/main")).object.sha}
function list(repo){return normalizePages(JSON.parse(gh("api","--paginate","--slurp","repos/"+repo+"/pulls?state=all&sort=created&direction=asc&per_page=100")))}
function stable(repo,plan=null,batchNumber=null){
  const b=mainSha(repo),a=list(repo),c=list(repo),d=mainSha(repo);
  if(b!==d)fail("main moved during enumeration; refresh candidate");
  if(!plan){
    if(JSON.stringify(a.map(identity))!==JSON.stringify(c.map(identity)))fail("PRs moved during full inventory; refresh snapshot");
  }else{
    const selected=new Set(plan.rows.filter(p=>p.action==="include"||p.action==="covered").map(p=>p.number));
    const relevant=p=>selected.has(p.number)||p.number===batchNumber||(p.batch&&p.state==="open");
    const current=new Set(c.map(p=>p.number));
    if(a.some(p=>!current.has(p.number))||JSON.stringify(a.filter(relevant).map(identity))!==JSON.stringify(c.filter(relevant).map(identity)))fail("Selected inputs, batch or inventory coverage moved during enumeration");
  }
  return {main:d,prs:c};
}
function readPlan(path){const p=JSON.parse(readFileSync(path,"utf8"));validatePlan(p);return p}
function writePlan(path,p){writeFileSync(path,JSON.stringify(p,null,2)+"\n",{flag:"wx"});}
function liveCheck(plan,batchNumber=null){
  const s=stable(plan.repo,plan,batchNumber);
  if(batchNumber!==null){
    const p=s.prs.find(p=>p.number===batchNumber);
    assertFrozenCandidate(p);
  }
  const d=classifyDrift(plan,s.main,s.prs,batchNumber);
  if(d.blocking)fail("Selected snapshot changed: "+JSON.stringify(d)+"; refresh and reclassify");
  return {...s,nextBacklog:d.nextBacklog};
}
function checkRepo(repo,cwd){
  const remote=git(cwd,"remote","get-url","origin").replace(/\.git$/,"");
  if(!["https://github.com/"+repo,"git@github.com:"+repo,"ssh://git@github.com/"+repo].some(s=>s.toLowerCase()===remote.toLowerCase()))fail("origin is not the planned GitHub repository");
  if(git(cwd,"rev-parse","--is-shallow-repository")!=="false")fail("Full Git history required for reliable ancestry");
}
function fetchRef(cwd,ref,expected){
  git(cwd,"fetch","--no-tags","origin",ref);
  const actual=git(cwd,"rev-parse","FETCH_HEAD");
  if(actual!==expected)fail("Remote ref changed: "+ref+" expected "+expected+" got "+actual);
  return actual;
}
function ancestor(cwd,head,tip){
  const p=spawnSync("git",["merge-base","--is-ancestor",head,tip],{cwd,encoding:"utf8"});
  if(p.error)throw p.error;
  if(p.status===0)return true;
  if(p.status===1)return false;
  fail("Unable to prove ancestry: "+head+" "+(p.stderr??""));
}
function ensureObjects(cwd,rows){
  const missing=rows.filter(p=>{
    const result=spawnSync("git",["cat-file","-e",p.head+"^{commit}"],{cwd,stdio:"ignore"});
    if(result.error)throw result.error;
    return result.status!==0;
  });
  for(let i=0;i<missing.length;i+=50){
    git(cwd,"fetch","--no-tags","origin",...missing.slice(i,i+50).map(p=>"refs/pull/"+p.number+"/head"));
  }
  for(const p of missing)git(cwd,"cat-file","-e",p.head+"^{commit}");
}
function coverageIssues(plan,contains,ignoreBatch=null){
  const byNumber=new Map(plan.rows.map(p=>[p.number,p])),issues=[];
  for(const p of plan.rows){
    if(p.number===ignoreBatch)continue;
    if(p.action==="defer"&&contains(p.head,"candidate")&&!contains(p.head,"base"))
      issues.push({number:p.number,reason:"Deferred head newly enters candidate; explicitly include or classify covered"});
    if(p.action==="covered"){
      const parent=byNumber.get(p.coveredBy);
      if(!parent||!contains(p.head,parent.head)||!contains(p.head,"candidate"))
        issues.push({number:p.number,reason:"Claimed coverage by #"+p.coveredBy+" not proved"});
    }
  }
  return issues;
}
function diffPaths(cwd,from,to,deletedOnly=false){
  const args=["diff","--no-renames","--name-only","-z",...(deletedOnly?["--diff-filter=D"]:[]),from,to,"--"];
  const raw=execFileSync("git",args,{cwd,encoding:"utf8",maxBuffer:64*1024*1024});
  return raw?raw.slice(0,-1).split("\0"):[];
}
function assertTreeScope(plan,cwd,chosen,tip=null){
  const approved=new Set(plan.approvedDeletions??[]),allowed=new Set();
  for(const p of chosen){
    const bases=git(cwd,"merge-base","--all",plan.base,p.head).split("\n");
    if(bases.length!==1||!/^[a-f0-9]{40}$/.test(bases[0]))fail("Ambiguous source merge base #"+p.number);
    for(const path of diffPaths(cwd,bases[0],p.head))allowed.add(path);
    const removed=diffPaths(cwd,bases[0],p.head,true).filter(path=>!approved.has(path));
    if(removed.length)fail("Unapproved source deletions #"+p.number+": "+JSON.stringify(removed));
  }
  if(tip!==null){
    const unexpected=diffPaths(cwd,plan.base,tip).filter(path=>!allowed.has(path));
    const removed=diffPaths(cwd,plan.base,tip,true).filter(path=>!approved.has(path));
    if(unexpected.length||removed.length)fail("Candidate tree outside approved scope: "+JSON.stringify({unexpected,removed}));
  }
}

function verifyLocal(plan,worktree,batchNumber=null){
  const s=liveCheck(plan,batchNumber),chosen=validatePlan(plan);
  checkRepo(plan.repo,worktree);
  if(git(worktree,"status","--porcelain"))fail("Integration worktree is not clean");
  const branch=git(worktree,"symbolic-ref","--short","HEAD");
  if(!/^batch\/[A-Za-z0-9][A-Za-z0-9._/-]*$/.test(branch))fail("Expected explicit batch/* branch");
  const tip=git(worktree,"rev-parse","HEAD");
  if(!ancestor(worktree,plan.base,tip))fail("Candidate does not contain the pinned main");
  ensureObjects(worktree,plan.rows.filter(p=>p.action!=="merged"));
  for(const p of chosen)if(!ancestor(worktree,p.head,tip))fail("Candidate lacks exact source head #"+p.number);
  assertTreeScope(plan,worktree,chosen,tip);
  const issues=coverageIssues(plan,(head,target)=>ancestor(worktree,head,target==="candidate"?tip:target==="base"?plan.base:target),batchNumber);
  // Check current non-selected heads as well as the original snapshot. A new PR
  // may point to an ancestor already entering this candidate, so do not merely
  // ignore a changed PR number or trust disjoint filenames.
  ensureObjects(worktree,s.nextBacklog);
  for(const p of s.nextBacklog){
    if(ancestor(worktree,p.head,tip)&&!ancestor(worktree,p.head,plan.base))
      issues.push({number:p.number,reason:"New/changed deferred head enters candidate; explicitly classify coverage"});
  }
  if(issues.length)fail("Unexpected or unproved source coverage: "+JSON.stringify(issues));
  if(batchNumber!==null){
    const b=s.prs.find(p=>p.number===batchNumber);
    if(b.head!==tip||b.headRef!==branch)fail("Published batch head/branch does not match local candidate");
  }
  return {tip,branch,chosen,snapshot:s};
}
function stage(plan,worktree,branch){
  const chosen=validatePlan(plan);
  if(!chosen.length)fail("No ready source PR selected");
  if(!/^batch\/[A-Za-z0-9][A-Za-z0-9._/-]*$/.test(branch))fail("Use a new batch/* branch");
  const s=liveCheck(plan);
  if(s.prs.some(p=>p.batch&&p.state==="open"))fail("Existing open batch candidate; reconcile it first");
  const cwd=process.cwd();checkRepo(plan.repo,cwd);
  const dst=resolve(worktree);
  if(existsSync(dst))fail("Worktree path already exists; do not overwrite");
  git(cwd,"check-ref-format","--branch",branch);
  fetchRef(cwd,"refs/heads/main",plan.base);
  for(const p of chosen)fetchRef(cwd,"refs/pull/"+p.number+"/head",p.head);
  assertTreeScope(plan,cwd,chosen);
  git(cwd,"worktree","add","-b",branch,dst,plan.base);
  for(const p of chosen){
    if(ancestor(dst,p.head,"HEAD"))continue;
    try{git(dst,"merge","--no-ff","--no-edit",p.head)}
    catch(e){fail("Conflict or merge failure at #"+p.number+"; worktree retained at "+dst+". Resolve explicitly, merge remaining pinned heads, then verify. Nothing pushed.")}
  }
  const v=verifyLocal(plan,dst);
  console.log(JSON.stringify({staged:v.tip,branch:v.branch,worktree:dst,included:v.chosen.map(p=>p.number),nextBacklog:v.snapshot.nextBacklog,summary:summary(plan)},null,2));
}
function publish(plan,worktree){
  const v=verifyLocal(plan,worktree);
  if(!v.chosen.length)fail("No ready source PR selected");
  if(v.snapshot.prs.some(p=>p.batch&&p.state==="open"))fail("Existing open batch candidate; reconcile it first");
  // No force push. All source PRs stay open until their exact heads are verified in main.
  git(worktree,"push","origin","HEAD:refs/heads/"+v.branch);
  const current=verifyLocal(plan,worktree);
  if(current.tip!==v.tip||current.branch!==v.branch)fail("Local candidate changed during publish");
  const included=v.chosen.map(p=>"- #"+p.number+" "+p.head+" "+p.title).join("\n");
  const deferred=plan.rows.filter(p=>p.action==="defer").map(p=>"- #"+p.number+" "+p.head+" "+p.reason).join("\n");
  const covered=plan.rows.filter(p=>p.action==="covered").map(p=>"- #"+p.number+" "+p.head+" via #"+p.coveredBy+" "+p.reason).join("\n");
  const next=current.snapshot.nextBacklog.map(p=>"- #"+p.number+" "+p.head+" "+p.state+" (next backlog)").join("\n");
  const body="<!-- wearable-pr-batch:v1 -->\nPinned main: "+plan.base+"\nCandidate: "+v.tip+"\n\n## Included exact heads\n"+included+"\n\n## Covered by included heads\n"+covered+"\n\n## Deferred (remain tracked)\n"+deferred+"\n\n## New/changed deferred heads (not included)\n"+next+"\n\nExisting CI, independent review, risk-scope checks and release gates still apply. Merge with a merge commit (not squash/rebase), then reconcile exact source heads. No automatic source PR closure.";
  const url=gh("pr","create","--repo",plan.repo,"--base","main","--head",v.branch,"--draft","--title","Batch integration "+plan.base.slice(0,8),"--body",body);
  console.log(url);
}
function reconcile(plan,batchNumber){
  const s=stable(plan.repo),cwd=process.cwd();checkRepo(plan.repo,cwd);
  fetchRef(cwd,"refs/heads/main",s.main);
  const b=s.prs.find(p=>p.number===batchNumber);
  if(!b?.batch||!b.mergedAt||b.base!=="main")fail("Batch PR not confirmed merged to main");
  fetchRef(cwd,"refs/pull/"+b.number+"/head",b.head);
  if(!ancestor(cwd,b.head,s.main))fail("Batch head not in main; possible squash/rebase. Do not close sources.");
  validatePlan(plan);
  const selected=plan.rows.filter(p=>p.action==="include"||p.action==="covered");
  ensureObjects(cwd,selected);
  if(!ancestor(cwd,plan.base,b.head)||selected.some(p=>!ancestor(cwd,p.head,b.head)))fail("Merged batch does not prove the pinned plan coverage");
  assertTreeScope(plan,cwd,validatePlan(plan),b.head);
  const included=new Map(selected.map(p=>[p.number,p.head]));
  ensureObjects(cwd,s.prs.filter(p=>!(p.mergedAt&&p.base==="main")));
  const records=[];
  for(const p of s.prs){
    const covered=!(p.mergedAt&&p.base==="main")&&ancestor(cwd,p.head,s.main);
    records.push({number:p.number,head:p.head,status:statusAfter(p,covered),selected:included.has(p.number),headChanged:included.has(p.number)&&included.get(p.number)!==p.head});
  }
  const missing=[...included.keys()].filter(n=>!records.some(p=>p.number===n));
  const unresolved=records.filter(p=>p.selected&&!["MERGED_MAIN","COVERED_OPEN","COVERED_CLOSED"].includes(p.status));
  const newPRs=records.filter(p=>p.number!==batchNumber&&!plan.rows.some(q=>q.number===p.number)).map(p=>p.number);
  console.log(JSON.stringify({main:s.main,batch:batchNumber,total:records.length,missing,unresolved,newPRs,records},null,2));
  if(missing.length||unresolved.length)process.exitCode=2;
}
// Prepare one local, revision-pinned handoff; never submit it to a model or write a ref.
const REVIEW_LIMIT=200_000;
function reviewGit(cwd,args){
  return execFileSync("git",["--no-replace-objects","--no-lazy-fetch","--literal-pathspecs",...args],
    {cwd,maxBuffer:REVIEW_LIMIT+1,stdio:["ignore","pipe","pipe"]});
}
function reviewText(bytes){return new TextDecoder("utf-8",{fatal:true,ignoreBOM:true}).decode(bytes)}
function reviewInput(path){
  const bytes=readFileSync(path);
  if(bytes.length>REVIEW_LIMIT)fail("Review input exceeds packet limit");
  return reviewText(bytes);
}
function reviewPacket(base,head,criteriaPath,cwd=process.cwd()){
  const read=(...args)=>reviewText(reviewGit(cwd,args));
  for(const sha of [base,head]){
    if(!/^[a-f0-9]{40}$/.test(sha)||read("cat-file","-t",sha).trim()!=="commit")fail("Use exact commit SHAs for review");
  }
  if(read("rev-parse","--is-shallow-repository").trim()!=="false")fail("Full history required for review");
  reviewGit(cwd,["merge-base","--is-ancestor",base,head]);
  if(base===head)fail("No changed revision to review");
  const criteria=reviewInput(criteriaPath);
  if(!criteria.trim()||criteria.includes("\0"))fail("Provide original user acceptance criteria as nonempty UTF-8 text");
  const diff=(...flags)=>read("--attr-source="+head,"diff","--no-ext-diff","--no-textconv","--no-renames","--no-relative","--ignore-submodules=none","--no-color",...flags,base,head,"--");
  const raw=diff("--raw","--no-abbrev","-z");
  const patch=diff("--patch","--full-index","--src-prefix=a/","--dst-prefix=b/","--submodule=short");
  if(!raw||!patch)fail("No tree changes to review");
  const packet={schema:1,base,head,criteria,rawChanges:raw.split("\0").slice(0,-1),patch};
  packet.packetId=createHash("sha256").update(JSON.stringify(packet)).digest("hex");
  packet.reviewInstruction="Inspect original criteria and pinned source before author conclusions. For each finding return {claim,anchors:[{revision:'base' or 'head',path,start,end,quote}]} with 1-based inclusive lines and exact source text (LF between lines, no final line break). Include packetId and findings in the response object; use anchors:[] for missing evidence. A source match does not prove a defect. Compare original and proposed fix on the same acceptance conditions. Do not expand permissions.";
  packet.limits="Local packet only; no CI, independent review, source-readback, binary content or physical acceptance is established. Check current head before use. Share only after checking for confidential data. Git 2.43+ recommended.";
  const output=JSON.stringify(packet,null,2)+"\n";
  if(Buffer.byteLength(output,"utf8")>REVIEW_LIMIT)fail("Review packet exceeds 200000 bytes; split the scope explicitly instead of truncating evidence");
  return output;
}
// A returned review is untrusted data. Read only pinned Git objects, never run a proposed fix.
function reviewCheck(base,head,criteriaPath,findingsPath,cwd=process.cwd()){
  const packet=JSON.parse(reviewPacket(base,head,criteriaPath,cwd));
  const response=JSON.parse(reviewInput(findingsPath));
  if(!response||response.packetId!==packet.packetId||!Array.isArray(response.findings))fail("Review does not match this exact evidence packet");
  function inspect(anchor){
    const {revision,path,start,end,quote}=anchor??{};
    if(!["base","head"].includes(revision)||typeof path!=="string"||!path||path.includes("\0")||
      !Number.isSafeInteger(start)||!Number.isSafeInteger(end)||start<1||end<start||typeof quote!=="string")return "invalid_anchor";
    try{
      const entry=reviewText(reviewGit(cwd,["ls-tree","--full-tree","-z",packet[revision],"--",path]));
      const match=/^(100644|100755) blob ([a-f0-9]{40})\t([^\0]+)\0$/.exec(entry);
      if(!match||match[3]!==path)return "source_unavailable";
      const source=reviewText(reviewGit(cwd,["cat-file","blob",match[2]]));
      if(source.includes("\0"))return "source_unavailable";
      const lines=source.split(/\r?\n/);
      if(source.endsWith("\n"))lines.pop();
      return end<=lines.length&&lines.slice(start-1,end).join("\n")===quote?"source_match":"source_mismatch";
    }catch{return "source_unavailable";}
  }
  const findings=response.findings.map((finding,index)=>{
    if(!finding||typeof finding.claim!=="string"||!finding.claim.trim()||!Array.isArray(finding.anchors))fail("Invalid finding at index "+index);
    const anchors=finding.anchors.map(inspect);
    return {index,anchors,status:anchors.length&&anchors.every(x=>x==="source_match")?"anchors_match":"needs_evidence"};
  });
  return {packetId:packet.packetId,base,head,findings,approval:false,note:"Only quoted source is checked; correctness, reviewer identity, completeness and proposed fixes remain unverified. No merge or execution authorized."};
}

function writeScope(base, target, scopePath, cwd=process.cwd()){
  const gitBytes=(...args)=>execFileSync("git",["--no-replace-objects","--literal-pathspecs",...args],{cwd,maxBuffer:64*1024*1024,stdio:["ignore","pipe","pipe"]});
  const decode=bytes=>new TextDecoder("utf-8",{fatal:true,ignoreBOM:true}).decode(bytes);
  const scope=JSON.parse(decode(readFileSync(scopePath)));
  const validPath=p=>typeof p==="string"&&p.length>0&&!p.includes("\0")&&!p.startsWith("/")&&p.split("/").every(x=>x&&x!=="."&&x!=="..");
  const validList=a=>Array.isArray(a)&&a.every(validPath)&&new Set(a).size===a.length;
  if(!scope||scope.schema!==1||scope.base!==base||!validList(scope.allowedPaths)||!scope.allowedPaths.length||!validList(scope.approvedDeletions)||scope.approvedDeletions.some(p=>!scope.allowedPaths.includes(p)))fail("Invalid pinned write scope");
  const commit=sha=>/^[a-f0-9]{40}$/.test(sha)&&decode(gitBytes("cat-file","-t",sha)).trim()==="commit";
  if(!commit(base))fail("Use an exact base commit SHA");
  if(target==="index"){
    if(decode(gitBytes("rev-parse","HEAD")).trim()!==base)fail("HEAD moved; refresh scope before staging");
    if(gitBytes("ls-files","-u","-z").length)fail("Unmerged index; resolve explicitly");
    // Refuse merge/cherry-pick/rebase state: this guard is for ordinary source commits.
    for(const ref of ["MERGE_HEAD","CHERRY_PICK_HEAD","REVERT_HEAD","REBASE_HEAD"]){
      const p=spawnSync("git",["rev-parse","--verify","--quiet",ref],{cwd,stdio:"ignore"});
      if(p.error||p.status!==1)fail("Operation in progress or cannot verify: "+ref);
    }
  }else{
    if(!commit(target))fail("Use an exact target commit SHA or index");
    // One ordinary commit only: net diffs can hide unauthorized intermediate changes.
    const lineage=decode(gitBytes("rev-list","--parents","-n","1",target)).trim().split(/\s+/);
    if(lineage.length!==2||lineage[0]!==target||lineage[1]!==base)fail("Target must be one ordinary commit directly on pinned base");
  }
  const changed=deleted=>{
    const raw=decode(gitBytes("diff","--no-ext-diff","--no-renames","--name-only","-z",...(deleted?["--diff-filter=D"]:[]),...(target==="index"?["--cached",base]:[base,target]),"--"));
    return raw?raw.slice(0,-1).split("\0"):[];
  };
  const paths=changed(false),removed=changed(true),allowed=new Set(scope.allowedPaths),deletions=new Set(scope.approvedDeletions);
  const unexpected=paths.filter(p=>!allowed.has(p)),unapproved=removed.filter(p=>!deletions.has(p));
  if(!paths.length||unexpected.length||unapproved.length)fail("Write scope rejected: "+JSON.stringify({paths,unexpected,unapproved}));
  if(target==="index"&&decode(gitBytes("rev-parse","HEAD")).trim()!==base)fail("HEAD moved during scope check");
  return {base,target,paths,removed,note:"Path scope only; not a lock, content validation, CI, independent review or merge permission"};
}

function main(){
  const [cmd,...a]=process.argv.slice(2);
  if(cmd==="inventory"&&a.length===2){
    const [repo,path]=a;if(!/^[-\w.]+\/[-\w.]+$/.test(repo))fail("Invalid repository");
    const s=stable(repo),p=makePlan(repo,s.main,s.prs);writePlan(path,p);console.log(JSON.stringify(summary(p),null,2));
  }else if(cmd==="write-scope"&&a.length===3){
    console.log(JSON.stringify(writeScope(a[0],a[1],a[2]),null,2));
  }else if(cmd==="review-packet"&&a.length===3){
    process.stdout.write(reviewPacket(a[0],a[1],a[2]));
  }else if(cmd==="review-check"&&a.length===4){
    console.log(JSON.stringify(reviewCheck(a[0],a[1],a[2],a[3]),null,2));
  }else if(cmd==="stage"&&a.length===3)stage(readPlan(a[0]),a[1],a[2]);
  else if(cmd==="publish"&&a.length===2)publish(readPlan(a[0]),a[1]);
  else if(cmd==="verify"&&a.length===3&&/^[1-9]\d*$/.test(a[2])){
    const v=verifyLocal(readPlan(a[0]),a[1],Number(a[2]));
    console.log(JSON.stringify({head:v.tip,branch:v.branch,included:v.chosen.map(p=>p.number),nextBacklog:v.snapshot.nextBacklog,note:"Coverage verified; independent review and required CI still necessary"},null,2));
  }else if(cmd==="reconcile"&&a.length===2&&/^[1-9]\d*$/.test(a[1]))reconcile(readPlan(a[0]),Number(a[1]));
  else fail("Usage: write-scope BASE_SHA index|HEAD_SHA SCOPE_JSON | inventory OWNER/REPO PLAN | stage PLAN WORKTREE batch/NAME | publish PLAN WORKTREE | verify PLAN WORKTREE BATCH_PR | reconcile PLAN BATCH_PR | review-packet BASE_SHA HEAD_SHA CRITERIA_FILE | review-check BASE_SHA HEAD_SHA CRITERIA_FILE FINDINGS_FILE");
}
try{main()}catch(e){console.error(e.message);process.exitCode=1}
