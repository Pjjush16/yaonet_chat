package org.yaonet.app;

import android.app.Application;

import org.yaonet.core.Cfg;

import java.io.File;

/** 把 core 的落盘目录指到应用私有目录，其余逻辑与桌面端共用。 */
public class YaonetApp extends Application {

    static YaonetApp I;

    @Override
    public void onCreate() {
        super.onCreate();
        I = this;
        Cfg.setDir(new File(getFilesDir(), "yaonet"));
        Notifier.ensureChannels(this);
    }
}
