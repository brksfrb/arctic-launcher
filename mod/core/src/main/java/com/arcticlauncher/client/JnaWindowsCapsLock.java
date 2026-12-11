package com.arcticlauncher.client;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.util.function.Consumer;

/** Suppress the physical input before Windows changes its lock state. */
final class JnaWindowsCapsLock implements WindowsCapsLock.Backend {
	private static final int WH_KEYBOARD_LL = 13;
	private static final int VK_CAPITAL = 0x14;
	private static final int WM_KEYDOWN = 0x100;
	private static final int WM_KEYUP = 0x101;
	private static final int WM_SETFOCUS = 0x07;
	private static final int WM_KILLFOCUS = 0x08;
	private static final int WM_QUIT = 0x12;
	private static final int WM_NCDESTROY = 0x82;
	private static final int KEY_UP = 0xc0000000;
	private static final int LLKHF_UP = 0x80;
	private final Pointer handled = Pointer.createConstant(1);
	private final Pointer capsKey = Pointer.createConstant(VK_CAPITAL);
	private final User32 user = (User32) Native.loadLibrary("user32", User32.class);
	private final Kernel32 kernel = (Kernel32) Native.loadLibrary("kernel32", Kernel32.class);
	private final Comctl32 controls = (Comctl32) Native.loadLibrary("comctl32", Comctl32.class);
	private final int inputMessage = user.RegisterWindowMessageW(new WString("Arctic Caps Lock input"));
	// Keep the window callback alive as long as it is installed. It runs on the window thread.
	private final SubclassProc windowProc = this::windowMessage;
	private final WindowsCapsLock.Delivery delivery = new WindowsCapsLock.Delivery();
	private Pointer window;
	private Consumer<Boolean> sdlCapsLock;
	private boolean suppress;
	private Hook hook;
	// The hook reads this immutable snapshot and owns the physical press until its release.
	private volatile Target target;

	static WindowsCapsLock.Backend create() {
		return new JnaWindowsCapsLock();
	}

	private JnaWindowsCapsLock() {
		if (inputMessage == 0) {
			throw new IllegalStateException("Could not register the Caps Lock window message");
		}
	}

	@Override
	public void update(long hwnd, boolean suppress, Consumer<Boolean> sdlCapsLock) {
		if (window != null && Pointer.nativeValue(window) != hwnd) {
			stopHook();
			invalidate();
			controls.RemoveWindowSubclass(window, windowProc, null);
			window = null;
		}
		if (hwnd == 0) {
			return;
		}
		if (window == null) {
			Pointer handle = Pointer.createConstant(hwnd);
			if (controls.SetWindowSubclass(handle, windowProc, null, null) == 0) {
				return;
			}
			window = handle;
		}
		this.sdlCapsLock = sdlCapsLock;
		this.suppress = suppress;
		Target current = target;
		if (current != null && (!suppress || hook.failedRelease == current)) {
			invalidate();
		}
		if (hook == null) {
			hook = new Hook();
			hook.start();
		}
		publishTarget();
	}

	private void publishTarget() {
		if (target == null && suppress && window.equals(user.GetFocus())) {
			target = new Target(window, delivery.generation(), sdlCapsLock != null);
		}
	}

	private void stopHook() {
		if (hook != null) {
			hook.stop();
			hook = null;
		}
	}

	private void invalidate() {
		target = null;
		release(delivery.invalidate());
	}

	private Pointer windowMessage(Pointer hwnd, int message, Pointer wParam, Pointer lParam, Pointer id, Pointer data) {
		if (message == inputMessage) {
			int generation = (int) Pointer.nativeValue(wParam);
			int flags = (int) Pointer.nativeValue(lParam);
			if (flags < 0) {
				release(delivery.release(generation));
			} else if (target != null && delivery.press(generation,
					hwnd.equals(user.GetFocus()) && hwnd.equals(user.GetForegroundWindow()), flags)) {
				sendDown(hwnd, lParam);
			}
			return null;
		}
		if (message == WM_KILLFOCUS) {
			// A queued press belongs to the old focus, even if the same HWND regains focus before dispatch.
			invalidate();
		} else if (message == WM_SETFOCUS) {
			publishTarget();
		} else if (message == WM_NCDESTROY) {
			stopHook();
			target = null;
			delivery.invalidate();
			controls.RemoveWindowSubclass(hwnd, windowProc, id);
			window = null;
		}
		return controls.DefSubclassProc(hwnd, message, wParam, lParam);
	}

	private void sendDown(Pointer hwnd, Pointer flags) {
		Consumer<Boolean> sdl = sdlCapsLock;
		if (sdl == null) {
			user.SendMessageW(hwnd, WM_KEYDOWN, capsKey, flags);
			return;
		}
		// SDL flips its Caps modifier as it handles KEYDOWN. Seed it so the event reports the OS state,
		// and restore that state even if SDL ignores this key (e.g. it already considers the key down).
		boolean capsOn = (user.GetKeyState(VK_CAPITAL) & 1) != 0;
		sdl.accept(!capsOn);
		try {
			user.SendMessageW(hwnd, WM_KEYDOWN, capsKey, flags);
		} finally {
			sdl.accept(capsOn);
		}
	}

	private void release(int downFlags) {
		if (downFlags != 0) {
			user.SendMessageW(window, WM_KEYUP, capsKey, Pointer.createConstant(downFlags | KEY_UP));
		}
	}

	private final class Hook {
		// JNA holds a weak reference to the callback. Keep it alive for the lifetime of the hook.
		private final KeyboardProc callback = this::key;
		private volatile boolean stopping;
		private volatile int threadId;
		private volatile Target failedRelease;
		private boolean down;
		private Target pressedIn;

		void start() {
			Thread worker = new Thread(this::run, "Arctic Caps Lock");
			worker.setDaemon(true);
			worker.start();
		}

		void stop() {
			stopping = true;
			int id = threadId;
			if (id != 0) {
				user.PostThreadMessageW(id, WM_QUIT, null, null);
			}
		}

		private void run() {
			Pointer handle = null;
			try {
				// MSG fits on Win32 and Win64. PeekMessage creates the worker's message queue.
				Memory message = new Memory(64);
				user.PeekMessageW(message, null, 0, 0, 0);
				threadId = kernel.GetCurrentThreadId();
				if (!stopping) {
					handle = user.SetWindowsHookExW(WH_KEYBOARD_LL, callback, kernel.GetModuleHandleW(null), 0);
					// GetMessage also dispatches the sent messages carrying low-level hook callbacks.
					while (handle != null && !stopping && user.GetMessageW(message, null, 0, 0) > 0) {
						// The worker owns no windows.
					}
				}
			} catch (RuntimeException | LinkageError failure) {
				// The original input continues through Windows if the hook is unavailable.
			} finally {
				threadId = 0;
				if (handle != null) {
					user.UnhookWindowsHookEx(handle);
				}
			}
		}

		private Pointer key(int code, Pointer message, Pointer data) {
			if (code == 0 && !stopping && data.getInt(0) == VK_CAPITAL) {
				int flags = data.getInt(8);
				Target pressed = pressedIn;
				if ((flags & LLKHF_UP) != 0) {
					down = false;
					pressedIn = null;
					if (pressed != null) {
						if (!post(pressed, KEY_UP)) {
							failedRelease = pressed;
						}
						return handled;
					}
				} else if (pressed != null) {
					// Suppress repeats of this physical press through focus and text-entry changes.
					return handled;
				} else if (!down) {
					down = true;
					Target current = target;
					if (current != null && current.window.equals(user.GetForegroundWindow())) {
						// SDL resolves VK_CAPITAL itself when scan code is zero, even with raw input enabled.
						int scan = current.sdl ? 0 : (data.getInt(4) & 0xff) << 16 | (flags & 1) << 24;
						if (post(current, 1 | scan)) {
							pressedIn = current;
							return handled;
						}
					}
				}
			}
			return user.CallNextHookEx(null, code, message, data);
		}

		private boolean post(Target target, int flags) {
			return user.PostMessageW(target.window, inputMessage, target.generation, Pointer.createConstant(flags)) != 0;
		}
	}

	private static final class Target {
		final Pointer window;
		final Pointer generation;
		final boolean sdl;

		Target(Pointer window, int generation, boolean sdl) {
			this.window = window;
			this.generation = Pointer.createConstant(generation);
			this.sdl = sdl;
		}
	}

	// Use pointer-sized parameters for WPARAM, LPARAM, UINT_PTR and LRESULT, including in callbacks.
	public interface SubclassProc extends StdCallLibrary.StdCallCallback {
		Pointer callback(Pointer hwnd, int message, Pointer wParam, Pointer lParam, Pointer id, Pointer data);
	}

	public interface KeyboardProc extends StdCallLibrary.StdCallCallback {
		Pointer callback(int code, Pointer message, Pointer data);
	}

	public interface Comctl32 extends StdCallLibrary {
		int SetWindowSubclass(Pointer hwnd, SubclassProc proc, Pointer id, Pointer data);
		int RemoveWindowSubclass(Pointer hwnd, SubclassProc proc, Pointer id);
		Pointer DefSubclassProc(Pointer hwnd, int message, Pointer wParam, Pointer lParam);
	}

	public interface User32 extends StdCallLibrary {
		Pointer SetWindowsHookExW(int type, KeyboardProc proc, Pointer module, int thread);
		Pointer CallNextHookEx(Pointer hook, int code, Pointer message, Pointer data);
		int UnhookWindowsHookEx(Pointer hook);
		Pointer GetForegroundWindow();
		Pointer GetFocus();
		short GetKeyState(int key);
		int RegisterWindowMessageW(WString name);
		Pointer SendMessageW(Pointer hwnd, int message, Pointer wParam, Pointer lParam);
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
