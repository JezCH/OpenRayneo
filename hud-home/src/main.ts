// SPDX-License-Identifier: Apache-2.0
import { appContext } from 'rapp'
import { EdithHomeScene } from './HomeScene.ts'

export async function main(_argv: string[]): Promise<void> {
  // A normal SDK scene; no launcher replacement, spoofed navigation or raw packet.
  await appContext.runScene(EdithHomeScene, {on:'glasses'})
}
