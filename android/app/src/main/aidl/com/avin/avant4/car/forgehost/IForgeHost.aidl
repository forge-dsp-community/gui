package com.avin.avant4.car.forgehost;

import com.avin.avant4.car.forgehost.IForgeHostCallback;

interface IForgeHost {
    int getState();                                   // 0 NO_DEVICE, 1 TAKEN, 2 NO_ANSWER, 3 ONLINE
    String[] command(String line, int timeoutMs);     // ServiceSpecificException 1 = nicht verbunden, 2 = nicht erlaubt
    void registerCallback(IForgeHostCallback cb);
    void unregisterCallback(IForgeHostCallback cb);
    boolean releasePort(int seconds);
}
