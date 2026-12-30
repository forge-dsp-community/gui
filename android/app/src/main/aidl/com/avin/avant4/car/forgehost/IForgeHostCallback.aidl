package com.avin.avant4.car.forgehost;

oneway interface IForgeHostCallback {
    void onState(int state);
    void onEvent(String line);
}
