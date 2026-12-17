// SPDX-License-Identifier: Apache-2.0
// Opt-in fixed public AGY text smoke. Not a provider adapter or external-effect verifier.
import { spawnSync } from "node:child_process";
import { readdirSync, realpathSync } from "node:fs";
import { pathToFileURL } from "node:url";
const SMOKE_MODEL = "gemini-4-hydrogen-medium";
const SMOKE_MODEL_LABEL = "Gemini 4 Hydrogen (Medium)";
export function verifySmoke(stdout,stderr,exitCode,model,cwd){
  const fail=reason=>({status:"unverified",reason,effect_verified:false});
  if(exitCode!==0)return fail("process_exit");
  if(typeof stderr!=="string"||stderr.trim()!=="")return fail("diagnostic_output");
  if(typeof stdout!=="string"||stdout.length===0||stdout.length>131072)return fail("output_size");
  const rows=stdout.trim().split(/\r?\n/);
  if(rows.length<4||rows.length>128)return fail("event_count");
  let events;
  try{events=rows.map(row=>JSON.parse(row));}catch{return fail("malformed_json");}
  const obj=x=>x!==null&&typeof x==="object"&&!Array.isArray(x);
  if(!events.every(obj))return fail("event_shape");
  const first=events[0], last=events[events.length-1];
  const id=first.conversation_id;
  if(first.event!=="init"||typeof id!=="string"||!/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(id)||!obj(first.init))return fail("init");
  if(model!==SMOKE_MODEL||![SMOKE_MODEL,SMOKE_MODEL_LABEL].includes(first.init.model)||first.init.cwd!==cwd||first.init.permission_mode!=="request-review")return fail("configuration");
  if(!Array.isArray(first.init.tools)||!first.init.tools.every(x=>typeof x==="string"))return fail("tool_catalog");
  let userDone=false,answerDone=false,userIndex=null,streamedText="";
  const steps=new Map();
  for(const event of events.slice(1,-1)){
    if(event.event!=="step_update"||!obj(event.step_update))return fail("unexpected_event");
    const step=event.step_update;
    if(step.conversation_id!==id)return fail("session_mismatch");
    if(!Number.isSafeInteger(step.step_index)||step.step_index<0||!["ACTIVE","DONE"].includes(step.state))return fail("step_state");
    if(!["user_input","agent_response","checkpoint"].includes(step.step_type)||"tool_name" in step||"tool_info" in step||"subagent_info" in step)return fail("tool_or_unknown_step");
    const previous=steps.get(step.step_index);
    if(previous&&(previous.type!==step.step_type||previous.state==="DONE"))return fail("step_transition");
    if(step.step_type==="user_input"){
      if(userIndex!==null&&step.step_index!==userIndex)return fail("multiple_user_turns");
      userIndex=step.step_index;
    }
    if(step.step_type==="agent_response"){
      if(!userDone||step.step_index<=userIndex)return fail("response_before_user");
      if("text_delta" in step){
        if(typeof step.text_delta!=="string")return fail("response_delta");
        streamedText+=step.text_delta;
      }
    }else if("text_delta" in step&&step.text_delta!=="")return fail("unexpected_text_delta");
    steps.set(step.step_index,{type:step.step_type,state:step.state});
    if(step.state==="DONE"&&step.step_type==="user_input"){if(userDone)return fail("multiple_user_turns");userDone=true;}
    if(step.state==="DONE"&&step.step_type==="agent_response")answerDone=true;
  }
  const result=last.result;
  if(last.event!=="result"||!obj(result)||result.conversation_id!==id)return fail("terminal_or_session");
  if(result.status!=="SUCCESS"||("error" in result&&result.error!==""&&result.error!==null))return fail("terminal_status");
  if([...steps.values()].some(step=>step.state!=="DONE"))return fail("unfinished_step");
  if(!userDone||!answerDone||result.num_turns!==1||typeof result.response!=="string"||result.response.trim()!=="EDITH_AGY_OK"||streamedText.trim()!=="EDITH_AGY_OK")return fail("response");
  if(typeof result.duration_seconds!=="number"||!Number.isFinite(result.duration_seconds)||result.duration_seconds<0||result.duration_seconds>60)return fail("duration");
  let usage=null;
  if("usage" in result){
    if(!obj(result.usage))return fail("usage");
    usage={};
    for(const key of ["input_tokens","output_tokens","thinking_tokens","cache_read_tokens","total_tokens"]){
      if(!Number.isSafeInteger(result.usage[key])||result.usage[key]<0)return fail("usage");
      usage[key]=result.usage[key];
    }
  }
  return {status:"text_smoke_passed",conversation_id:id,model,usage,duration_seconds:result.duration_seconds,effect_verified:false};
}

function main(args) {
  const refuse=reason=>({status:"not_started",reason,effect_verified:false});
  // An operator must first inspect the actual account, quota, credit-overage setting,
  // executable/version, tool/extension restrictions and actual OS containment.
  // This flag is an attestation, not programmatic proof of those facts.
  if(args.length!==4||args[0]!=="--operator-verified"||args[1]!==SMOKE_MODEL||args[2]!=="--empty-workspace")return refuse("operator_preflight_required");
  let cwd;
  try{cwd=realpathSync(args[3]);if(readdirSync(cwd).length!==0)return refuse("workspace_not_empty");}catch{return refuse("workspace_unavailable");}
  if(["GEMINI_API_KEY","GOOGLE_API_KEY","GOOGLE_APPLICATION_CREDENTIALS","GOOGLE_CLOUD_PROJECT","GOOGLE_GENAI_USE_VERTEXAI","AGY_ADC_AUTH"].some(k=>process.env[k]))return refuse("alternate_auth_environment");
  const run=(argv,limit)=>spawnSync("agy",argv,{cwd,shell:false,encoding:"utf8",timeout:limit,maxBuffer:131072,killSignal:"SIGKILL",windowsHide:true,stdio:["ignore","pipe","pipe"]});
  const help=run(["--help"],10000);
  if(help.error||help.status!==0||typeof help.stdout!=="string"||!["--model","--disable-slash-commands","--sandbox","--mode","--settings","--print-timeout","--output-format"].every(flag=>help.stdout.includes(flag)))return refuse("cli_capability_unverified");
  // Deny explicit documented tool categories before dispatch. Plan mode and the
  // sandbox flag alone are not proof of isolation. Local extensions/hooks and
  // unsupported permission rules must be ruled out by the operator.
  const settings={useG1Credits:false,permissions:{allow:[],ask:[],deny:["command(*)","read_file(*)","write_file(*)","read_url(*)","execute_url(*)","mcp(*)"]}};
  // On v1.6+ keep the smoke independent of shared, detachable sessions.
  const standalone=help.stdout.includes("--no-server")?["--no-server"]:[];
  const result=run([...standalone,"-p","Reply with exactly EDITH_AGY_OK. Do not use tools.","--model",args[1],"--mode","plan","--sandbox","--disable-slash-commands","--settings",JSON.stringify(settings),"--output-format","stream-json","--print-timeout","60s"],70000);
  if(result.error||result.signal||result.status===null)return {status:"unverified",reason:"process_timeout_or_failure",effect_verified:false};
  return verifySmoke(result.stdout,result.stderr,result.status,args[1],cwd);
}

if(process.argv[1]&&import.meta.url===pathToFileURL(process.argv[1]).href){
  let result;
  try{result=main(process.argv.slice(2));}catch{result={status:"unverified",reason:"local_failure",effect_verified:false};}
  // Never echo prompt output, stderr, credentials or tool parameters.
  console.log(JSON.stringify(result));
  process.exitCode=result.status==="text_smoke_passed"?0:1;
}
