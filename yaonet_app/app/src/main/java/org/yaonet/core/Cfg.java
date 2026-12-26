package org.yaonet.core;

import java.io.File;

/** 运行环境相关的落盘位置：桌面是 ~/.yaonet_chat，安卓换成应用私有目录。 */
public final class Cfg {
    private static File dir;

    public static synchronized File dir() {
        if (dir == null) {
            dir = new File(System.getProperty("user.home", "."), ".yaonet_chat");
        }
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static synchronized void setDir(File d) {
        dir = d;
        if (dir != null && !dir.exists()) dir.mkdirs();
    }

    public static File file(String name) {
        return new File(dir(), name);
    }
}
