package org.smartshare.android;

import android.os.ParcelFileDescriptor;

interface IShellService {
    void destroy() = 16777114;
    int launchScrcpyServer(String serverJarPath, String argsLine) = 1;
    boolean bridgeScrcpyVideo(in ParcelFileDescriptor destFd) = 2;
    void stopScrcpyServer() = 3;
}
