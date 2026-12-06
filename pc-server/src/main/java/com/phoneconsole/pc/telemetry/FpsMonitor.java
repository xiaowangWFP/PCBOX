package com.phoneconsole.pc.telemetry;

import com.phoneconsole.pc.runtime.AppPaths;
import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.ptr.DoubleByReference;
import com.sun.jna.ptr.IntByReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * 基于 Windows ETW（DXGI / D3D9 / DxgKrnl）的实时屏幕与前台应用帧率采集器。
 * <p>
 * 加载原生 fps_probe.dll，同时追踪：
 * 1. 前台窗口所属进程的真实渲染帧率（appFps）；
 * 2. 系统屏幕合成/扫描输出帧率（screenFps）。
 */
public final class FpsMonitor {

    private static final Logger log = LoggerFactory.getLogger(FpsMonitor.class);

    public static final class Sample {
        public final double fps;
        public final String source;

        public Sample(double fps, String source) {
            this.fps = fps;
            this.source = source;
        }
    }

    public interface NativeApi extends Library {
        int fps_start();

        void fps_set_target_pid(int pid);

        int fps_get(DoubleByReference outAppFps, DoubleByReference outScreenFps);

        void fps_stop();
    }

    private NativeApi api;
    private volatile boolean started;

    public synchronized boolean start() {
        if (started) {
            return true;
        }
        if (!Platform.isWindows()) {
            return false;
        }
        Path dll = resolveDllPath();
        if (dll == null) {
            log.info("未找到 fps_probe.dll，实时屏幕帧率采集未启用");
            return false;
        }
        try {
            api = Native.load(dll.toString(), NativeApi.class);
            if (api.fps_start() == 1) {
                started = true;
                log.info("实时屏幕帧率 ETW 采集已启动（{}）", dll);
                return true;
            }
            log.warn("fps_probe.dll 启动 ETW 会话失败（可能需要加入 Performance Log Users 或管理员权限）");
        } catch (Throwable t) {
            log.warn("加载 fps_probe.dll 失败：{}", t.getMessage());
        }
        api = null;
        return false;
    }

    public synchronized Sample sample() {
        if (!started || api == null) {
            return new Sample(-1, "");
        }
        try {
            int fgPid = foregroundPid();
            api.fps_set_target_pid(fgPid);
            DoubleByReference appRef = new DoubleByReference(-1.0);
            DoubleByReference scrRef = new DoubleByReference(-1.0);
            if (api.fps_get(appRef, scrRef) != 1) {
                return new Sample(-1, "");
            }
            double appFps = appRef.getValue();
            double scrFps = scrRef.getValue();
            if (appFps >= 1.0) {
                return new Sample(Math.round(appFps * 10.0) / 10.0, "foreground");
            }
            if (scrFps >= 0.0) {
                return new Sample(Math.round(scrFps * 10.0) / 10.0, "desktop");
            }
        } catch (Throwable t) {
            log.debug("读取实时 FPS 异常：{}", t.getMessage());
        }
        return new Sample(-1, "");
    }

    /**
     * 对采集到的原始 FPS 做舍入与刷新率合理化处理：
     * 1. desktop（桌面合成）物理上不可能超过显示器刷新率，超限时直接钳位到 displayHz；
     * 2. foreground（前台应用）在略微超过刷新率的抖动区间内（如 VSync 窗口边缘 +1~3 FPS）吸附到 displayHz，
     *    同时保留真实无锁帧游戏的高帧率（如 300+ FPS）。
     */
    public static double normalizeFps(double rawFps, String source, double displayHz) {
        if (!Double.isFinite(rawFps) || rawFps < 0.0) {
            return -1.0;
        }
        double fps = Math.round(rawFps * 10.0) / 10.0;
        if (displayHz > 0.0) {
            if ("foreground".equals(source) || "app".equals(source)) {
                double jitterMargin = Math.max(2.0, displayHz * 0.015);
                if (fps > displayHz && fps <= displayHz + jitterMargin) {
                    fps = displayHz;
                }
            } else if (fps > displayHz) {
                fps = displayHz;
            }
        }
        return fps;
    }

    public synchronized void stop() {
        if (!started || api == null) {
            return;
        }
        try {
            api.fps_stop();
        } catch (Throwable ignored) {
            // ignore
        } finally {
            started = false;
            api = null;
        }
    }

    private static int foregroundPid() {
        try {
            WinDef.HWND hwnd = User32.INSTANCE.GetForegroundWindow();
            if (hwnd == null) {
                return 0;
            }
            IntByReference pidRef = new IntByReference();
            User32.INSTANCE.GetWindowThreadProcessId(hwnd, pidRef);
            return Math.max(0, pidRef.getValue());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static Path resolveDllPath() {
        return AppPaths.resolveExistingFile(
                "native\\fps_probe.dll",
                "pc-server\\native\\fps_probe.dll",
                "drivers\\fps\\fps_probe.dll",
                "..\\drivers\\fps\\fps_probe.dll");
    }
}

