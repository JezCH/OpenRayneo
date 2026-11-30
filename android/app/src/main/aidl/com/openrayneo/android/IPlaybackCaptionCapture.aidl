// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android;

interface IPlaybackCaptionCapture {
    void destroy() = 16777114;
    void startCapture(IBinder clientLifetime) = 1;
    // PCM16 little-endian; bounded to 3200 bytes per call (1600 samples).
    byte[] readPcm() = 2;
    void stopCapture() = 3;
}
