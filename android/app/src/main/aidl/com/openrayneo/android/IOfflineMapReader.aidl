// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android;
import android.os.ParcelFileDescriptor;
import com.openrayneo.android.IOfflineMapResult;
oneway interface IOfflineMapReader {
    void validate(in ParcelFileDescriptor source, IOfflineMapResult callback);
    void readWindow(in ParcelFileDescriptor source, int zoom, int x0, int y0, int x1, int y1, IOfflineMapResult callback);
}
