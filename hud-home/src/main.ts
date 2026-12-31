// SPDX-License-Identifier: Apache-2.0
import {appContext} from 'rapp'
import {EdithHomeScene} from './HomeScene.ts'
import {PairingScene} from './PairingScene.ts'
export async function main(_argv:string[]):Promise<void>{
  await appContext.runScene(EdithHomeScene,{on:'glasses'})
  await appContext.runScene(PairingScene,{on:'phone'})
}
