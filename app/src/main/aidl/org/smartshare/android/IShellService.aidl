package org.smartshare.android;

import android.os.ParcelFileDescriptor;

interface IShellService {
    void destroy() = 16777114;
    int launchScrcpyServer(in ParcelFileDescriptor serverJarFd, String argsLine) = 1;
    boolean bridgeScrcpyVideo(in ParcelFileDescriptor destFd, String packageName) = 2;
    boolean bridgeLocalSocket(in ParcelFileDescriptor sockFd, String socketName) = 3;
    void stopScrcpyServer() = 4;
    boolean grantAppOp(String packageName, String op) = 5;
    boolean readContentUri(String uriString, in ParcelFileDescriptor destFd) = 6;
}
