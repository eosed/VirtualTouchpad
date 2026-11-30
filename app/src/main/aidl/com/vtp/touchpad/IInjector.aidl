package com.vtp.touchpad;

/**
 * Shizuku 用户服务（shell 身份）的注入接口。
 * oneway：注入是「发出去就不管」的操作，不让 binder 往返拖慢拖动。
 */
oneway interface IInjector {
    void touch(int action, float x, float y);
    void key(int code);
}
