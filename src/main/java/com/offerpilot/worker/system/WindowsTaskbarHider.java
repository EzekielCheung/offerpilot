package com.offerpilot.worker.system;

import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.ptr.IntByReference;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 把自动化浏览器的窗口从 Windows 任务栏里抹掉。
 *
 * <p>三个 Edge 实例虽然被放在屏幕外，Windows 仍然给它们画任务栏图标，用户看着就是
 * 三个多余的 Edge 图标。CDP 的 {@code Browser.setWindowBounds} 只能改位置和大小，
 * 改不了窗口样式；Playwright 也没有窗口管理 API，所以只能走 Win32。</p>
 *
 * <p>做法是给窗口加 {@code WS_EX_TOOLWINDOW}、清掉 {@code WS_EX_APPWINDOW}：
 * 工具窗口不会出现在任务栏，也不会出现在 Alt+Tab 里，但仍然是正常的可交互窗口，
 * CDP 截图、鼠标事件照常工作。</p>
 *
 * <p><b>怎么认出哪些 Edge 是我们起的：</b>用「本 JVM 的后代进程」这个判据。
 * 原本想按命令行里的 {@code --user-data-dir} 匹配，但实测 Windows 上
 * {@code ProcessHandle.info().commandLine()} 对别的进程返回空串，一个都匹配不到；
 * 而 {@code command()}（可执行文件路径）能正常读到。Playwright 的 driver 和它拉起的
 * Edge 都是当前 JVM 的后代，用户自己开的 Edge 不会落在这一条链上，这是最稳的边界。</p>
 */
public final class WindowsTaskbarHider {

    private static final int GWL_EXSTYLE = -20;
    private static final int WS_EX_TOOLWINDOW = 0x00000080;
    private static final int WS_EX_APPWINDOW = 0x00040000;

    private WindowsTaskbarHider() {
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** 给本客户端拉起的所有 Edge 窗口去掉任务栏图标，返回改动了几个窗口 */
    public static int hide() {
        if (!windows()) {
            return 0;
        }
        Set<Long> pids = ourBrowserPids();
        if (pids.isEmpty()) {
            return 0;
        }
        AtomicInteger changed = new AtomicInteger();
        User32.INSTANCE.EnumWindows((hWnd, data) -> {
            IntByReference pidRef = new IntByReference();
            User32.INSTANCE.GetWindowThreadProcessId(hWnd, pidRef);
            if (!pids.contains((long) pidRef.getValue())) {
                return true;
            }
            int style = User32.INSTANCE.GetWindowLong(hWnd, GWL_EXSTYLE);
            // 保留其它样式，只动这两个标志位
            int wanted = (style | WS_EX_TOOLWINDOW) & ~WS_EX_APPWINDOW;
            if (wanted != style) {
                // 关键：Windows 只在窗口"隐藏 → 重建"时重新评估任务栏资格。
                // 只改样式位的话，已经画出来的任务栏按钮不会消失（实测踩过）。
                User32.INSTANCE.ShowWindow(hWnd, WinUser.SW_HIDE);
                User32.INSTANCE.SetWindowLong(hWnd, GWL_EXSTYLE, wanted);
                User32.INSTANCE.ShowWindow(hWnd, WinUser.SW_SHOWNORMAL);
                changed.incrementAndGet();
            }
            return true;
        }, null);
        return changed.get();
    }

    /** 诊断用：找到几个窗口、其中几个已经没有任务栏图标了 */
    public static Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("found", 0);
        result.put("hidden", 0);
        if (!windows()) {
            return result;
        }
        Set<Long> pids = ourBrowserPids();
        if (pids.isEmpty()) {
            return result;
        }
        AtomicInteger found = new AtomicInteger();
        AtomicInteger hidden = new AtomicInteger();
        User32.INSTANCE.EnumWindows((hWnd, data) -> {
            IntByReference pidRef = new IntByReference();
            User32.INSTANCE.GetWindowThreadProcessId(hWnd, pidRef);
            if (!pids.contains((long) pidRef.getValue())) {
                return true;
            }
            found.incrementAndGet();
            int style = User32.INSTANCE.GetWindowLong(hWnd, GWL_EXSTYLE);
            if ((style & WS_EX_TOOLWINDOW) != 0) {
                hidden.incrementAndGet();
            }
            return true;
        }, null);
        result.put("found", found.get());
        result.put("hidden", hidden.get());
        return result;
    }

    /** 当前 JVM 的后代进程里，可执行文件是 msedge.exe 的那些 */
    private static Set<Long> ourBrowserPids() {
        long root = ProcessHandle.current().pid();
        Set<Long> pids = new HashSet<>();
        ProcessHandle.allProcesses().forEach(process -> {
            try {
                if (!process.info().command().orElse("").toLowerCase().contains("msedge.exe")) {
                    return;
                }
                if (isDescendantOf(process, root)) {
                    pids.add(process.pid());
                }
            } catch (Exception ignore) {
                // 进程刚好退出，跳过
            }
        });
        return pids;
    }

    private static boolean isDescendantOf(ProcessHandle process, long rootPid) {
        ProcessHandle current = process;
        // 防环：父链异常时别死循环
        for (int depth = 0; depth < 16 && current != null; depth++) {
            if (current.pid() == rootPid) {
                return true;
            }
            current = current.parent().orElse(null);
        }
        return false;
    }
}
