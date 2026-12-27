package dev.biloo.clipsync;

import android.os.ParcelFileDescriptor;

interface IShizukuClipHelper {
    void destroy() = 16777114;
    ParcelFileDescriptor readContentUri(String uriString) = 1;
}
