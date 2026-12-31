// SPDX-License-Identifier: Apache-2.0
import {Column,Text,TextField,Button,Space,UIScene,phoneShell,state,type UI} from 'rapp'
import {pair,unpair,linkStatus} from './homeLink.ts'
/** One-time local development authorization. The actual layout editor stays in EDITH Android. */
export class PairingScene extends UIScene {
  private readonly code=state('')
  protected override onCreate():void {super.onCreate();void phoneShell.setPage('EDITH 개발 연결',false)}
  protected override buildContent():UI {
    return Column({},[
      Text({str:'EDITH 안경 홈 연결'}),Space(12),
      Text({str:'EDITH 앱 > 안경 홈 설정에서 개발 연결을 허용한 뒤 코드를 입력하세요. 이 화면은 개발용이며 기존 메인화면 설정을 대체하지 않습니다.'}),
      Space(12),TextField({bind:this.code,placeholder:'32자리 연결 코드'}).design({}),
      Space(8),Button({label:'연결 확인'}).onClick(()=>{if(pair(this.code.get()))this.code.set('')}),
      Space(8),Button({label:'연결 해제'}).onClick(()=>{unpair();this.code.set('')}),
      Space(12),Text({str:linkStatus})
    ]).style({padding:16})
  }
}
