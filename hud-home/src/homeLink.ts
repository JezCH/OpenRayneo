// SPDX-License-Identifier: Apache-2.0
import {TcpSocket,state,timers} from 'rapp'
import {parseFrame,type HomeFrame} from './homeModel.ts'
let credential=''
let generation=0
export const linkStatus=state('EDITH 앱에서 개발 연결을 허용하세요')
export function pair(value:string):boolean {
  const token=value.trim().toLowerCase()
  if(!/^[0-9a-f]{32}$/.test(token)) {linkStatus.set('연결 코드 32자리를 확인하세요');return false}
  credential=token;generation++;linkStatus.set('안경 화면에서 연결 확인 중');return true
}
export function unpair():void {credential='';generation++;linkStatus.set('연결 해제됨')}
export function pairing():{token:string;revision:number} {return {token:credential,revision:generation}}
// Only the loopback developer endpoint, read-only. No SDK host data is sent elsewhere.
export function readHome(token:string):Promise<HomeFrame|null> {
  if(!/^[0-9a-f]{32}$/.test(token))return Promise.resolve(null)
  return new Promise(resolve=>{
    const sock=new TcpSocket()
    let done=false,buffer=''
    let offData:(()=>void)|null=null,offError:(()=>void)|null=null,offClose:(()=>void)|null=null
    let timeout:unknown=null
    const finish=(result:HomeFrame|null)=>{
      if(done)return
      done=true
      if(timeout!==null)timers.clearTimeout(timeout)
      offData?.();offError?.();offClose?.()
      void sock.close().catch(()=>{})
      resolve(result)
    }
    timeout=timers.setTimeout(()=>finish(null),2200)
    offData=sock.onData(chunk=>{
      if(done)return
      if(buffer.length+chunk.length>9216){finish(null);return}
      for(const b of chunk){if(b>127){finish(null);return};buffer+=String.fromCharCode(b)}
      const end=buffer.indexOf('\r\n\r\n')
      if(end<0)return
      if(end>1024){finish(null);return}
      const head=buffer.slice(0,end).split('\r\n')
      if(!/^HTTP\/1\.1 200 /.test(head[0]??'')){finish(null);return}
      const lengths=head.filter(l=>/^Content-Length:/i.test(l))
      const length=lengths.length===1?Number(lengths[0].slice(lengths[0].indexOf(':')+1).trim()):NaN
      if(!Number.isInteger(length)||length<1||length>8192){finish(null);return}
      const body=buffer.slice(end+4)
      if(body.length<length)return
      if(body.length!==length){finish(null);return}
      try{finish(parseFrame(JSON.parse(body)))}catch{finish(null)}
    })
    offError=sock.onError(()=>finish(null))
    offClose=sock.onClose(()=>finish(null))
    void (async()=>{
      try {
        await sock.connect({host:'127.0.0.1',port:28766,tls:false,connectTimeoutMs:1000})
        if(done)return
        const req='GET /v1/hud/home HTTP/1.1\r\nHost: 127.0.0.1:28766\r\nAuthorization: Bearer '+token+'\r\nConnection: close\r\n\r\n'
        await sock.send(new Uint8Array(Array.from(req,x=>x.charCodeAt(0))))
      }catch{finish(null)}
    })()
  })
}
