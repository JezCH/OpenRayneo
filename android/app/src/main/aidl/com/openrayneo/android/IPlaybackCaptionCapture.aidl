// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android;

interface IPlaybackCaptionCapture {
    void destroy() = 16777114;
    void startCapture(IBinder clientLifetime) = 1;
    short[] readPcm() = 2;
    void stopCapture() = 3;
}
