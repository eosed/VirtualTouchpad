package com.vtp.touchpad;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * Shizuku 后端的注入进程：由 Shizuku 以 shell 身份拉起（bindUserService），
 * 跑在独立进程里，通过 binder 收事件再转给 InjectorCore。
 */
public class InjectorService extends Service {

    private final IInjector.Stub binder = new IInjector.Stub() {
        @Override
        public void touch(int action, float x, float y) {
            InjectorCore.touch(action, x, y);
        }

        @Override
        public void key(int code) {
            InjectorCore.key(code);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }
}
