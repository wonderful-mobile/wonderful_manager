package org.wonderful.kernelmanager.root;

interface IShizukuShellService {
    void destroy() = 16777114;
    int getUid() = 1;
    String exec(String command) = 2;
}
