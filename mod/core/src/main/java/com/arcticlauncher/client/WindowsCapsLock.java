package com.arcticlauncher.client;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;
import java.util.Locale;

/** Intercepts a physical press before Win32 changes the lock state and copies it to the game window. */
public final class WindowsCapsLock {
	private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
	private static final int WH_KEYBOARD_LL = 13;
	private static final int VK_CAPITAL = 0x14;
	private static final int WM_KEYDOWN = 0x100;
	private static final int WM_KEYUP = 0x101;
	private static final int WM_QUIT = 0x12;
	// Only the game thread creates the backend and publishes window state. The hook thread owns the press state.
	private static WindowsCapsLock backend;
	private static volatile boolean unavailable;
	private final Pointer handled = Pointer.createConstant(1);
	private final Pointer capsKey = Pointer.createConstant(VK_CAPITAL);
	// JNA holds a weak reference to the callback. Keep it alive for the lifetime of the hook.
	private final KeyboardProc callback = this::key;
	private volatile Window window;
	private volatile boolean stopping;
	private volatile int threadId;
	private final User32 user;
	private boolean down;
	private Window pressedIn;

	private WindowsCapsLock(Window initial) {
		window = initial;
		user = (User32) Native.loadLibrary("user32", User32.class);
		Kernel32 kernel = (Kernel32) Native.loadLibrary("kernel32", Kernel32.class);
		Thread worker = new Thread(() -> run(kernel), "Arctic Caps Lock");
		worker.setDaemon(true);
		Runtime.getRuntime().addShutdownHook(new Thread(this::stop, "Arctic Caps Lock shutdown"));
		worker.start();
	}

	public static boolean supported() {
		return WINDOWS && !unavailable;
	}

	/** Use the actual HWND, including after a legacy fullscreen switch recreates it. */
	public static void update(long hwnd, boolean bound, CapsLock.Context context, boolean sdl) {
		if (!supported()) {
			return;
		}
		boolean suppress = context.suppressToggle(bound, true);
		if (backend == null) {
			if (!suppress || hwnd == 0) {
				return;
			}
			try {
				backend = new WindowsCapsLock(new Window(hwnd, suppress, sdl));
			} catch (RuntimeException | LinkageError failure) {
				unavailable = true;
			}
		} else {
			Window previous = backend.window;
			if (previous.hwnd != hwnd || previous.suppress != suppress) {
				backend.window = new Window(hwnd, suppress, sdl);
			}
		}
	}

	public static void shutdown() {
		unavailable = true;
		if (backend != null) {
			backend.stop();
		}
	}

	private void stop() {
		stopping = true;
		int id = threadId;
		if (id != 0) {
			user.PostThreadMessageW(id, WM_QUIT, null, null);
		}
	}

	private void run(Kernel32 kernel) {
		Pointer hook = null;
		try {
			// MSG fits in 64 bytes on both Win32 and Win64. PeekMessage creates this thread's message queue.
			Memory message = new Memory(64);
			user.PeekMessageW(message, null, 0, 0, 0);
			threadId = kernel.GetCurrentThreadId();
			if (stopping) {
				return;
			}
			hook = user.SetWindowsHookExW(WH_KEYBOARD_LL, callback, kernel.GetModuleHandleW(null), 0);
			if (hook != null) {
				// GetMessage also dispatches the sent messages carrying low-level hook callbacks.
				while (!stopping && user.GetMessageW(message, null, 0, 0) > 0) {
					// The worker owns no windows.
				}
			}
		} catch (RuntimeException | LinkageError failure) {
			// The original input continues through Windows if the hook is unavailable.
		} finally {
			unavailable = true;
			threadId = 0;
			if (hook != null) {
				user.UnhookWindowsHookEx(hook);
			}
		}
	}

	private Pointer key(int code, Pointer message, Pointer data) {
		if (code == 0 && !stopping && data.getInt(0) == VK_CAPITAL) {
			boolean release = (data.getInt(8) & 0x80) != 0; // KBDLLHOOKSTRUCT.flags: LLKHF_UP
			Window target = window;
			Window pressed = pressedIn;
			if (release) {
				down = false;
				pressedIn = null;
				if (pressed != null && focused(pressed, target) && post(pressed, data, true)) {
					return handled;
				}
			} else if (!down) {
				down = true;
				if (target.suppress && focused(target, target) && post(target, data, false)) {
					pressedIn = target;
					return handled;
				}
			} else if (pressed != null && focused(pressed, target)) {
				// One game press per physical press, even if it entered a text field or finished a rebind.
				return handled;
			}
		}
		return user.CallNextHookEx(null, code, message, data);
	}

	private boolean focused(Window target, Window current) {
		if (target.hwnd == 0 || target.hwnd != current.hwnd) {
			return false;
		}
		return target.handle.equals(user.GetForegroundWindow());
	}

	private boolean post(Window target, Pointer data, boolean release) {
		// SDL resolves VK_CAPITAL itself when scan code is zero, including with SDL raw keyboard input enabled.
		int scan = target.sdl ? 0 : (data.getInt(4) & 0xff) << 16 | (data.getInt(8) & 1) << 24;
		int flags = 1 | scan | (release ? 0xc0000000 : 0);
		return user.PostMessageW(target.handle, release ? WM_KEYUP : WM_KEYDOWN, capsKey, Pointer.createConstant(flags)) != 0;
	}

	private static final class Window {
		final long hwnd;
		final Pointer handle;
		final boolean suppress;
		final boolean sdl;

		Window(long hwnd, boolean suppress, boolean sdl) {
			this.hwnd = hwnd;
			this.handle = Pointer.createConstant(hwnd);
			this.suppress = suppress;
			this.sdl = sdl;
		}
	}

	// Use pointer-sized parameters for WPARAM, LPARAM and LRESULT, including in the stdcall callback.
	public interface KeyboardProc extends StdCallLibrary.StdCallCallback {
		Pointer callback(int code, Pointer message, Pointer data);
	}

	public interface User32 extends StdCallLibrary {
		Pointer SetWindowsHookExW(int type, KeyboardProc proc, Pointer module, int thread);
		Pointer CallNextHookEx(Pointer hook, int code, Pointer message, Pointer data);
		int UnhookWindowsHookEx(Pointer hook);
		Pointer GetForegroundWindow();
		int PostMessageW(Pointer hwnd, int message, Pointer wParam, Pointer lParam);
		int PostThreadMessageW(int thread, int message, Pointer wParam, Pointer lParam);
		int PeekMessageW(Pointer msg, Pointer hwnd, int min, int max, int flags);
		int GetMessageW(Pointer msg, Pointer hwnd, int min, int max);
	}

	public interface Kernel32 extends StdCallLibrary {
		int GetCurrentThreadId();
		Pointer GetModuleHandleW(Pointer name);
	}
}
