package com.arcticlauncher.client;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Suppress the physical input before Windows changes its lock state. */
final class JnaWindowsCapsLock implements WindowsCapsLock.Backend {
	private static final Logger LOG = Logger.getLogger(JnaWindowsCapsLock.class.getName());
	private static final int MAX_HOOK_FAILURES = 3;
	private static final long RETRY_DELAY = TimeUnit.SECONDS.toNanos(1);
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
	private final int inputMessage = user.RegisterWindowMessageW(new WString("Arctic Caps Lock input")); // i18n-ignore: internal Win32 window message name
	// Keep the window callback alive as long as it is installed. It runs on the window thread.
	private final SubclassProc windowProc = this::windowMessage;
	private final WindowsCapsLock.Delivery delivery = new WindowsCapsLock.Delivery();
	private Pointer window;
	private Consumer<Boolean> sdlCapsLock;
	private Runnable discardQueuedPresses;
	private boolean suppress;
	private boolean hasFocus;
	private boolean sentPress;
	private long focusLostAt = -1;
	private Hook hook;
	private int hookFailures;
	private long retryAt;
	private volatile int focusGeneration;
	// The hook reads this snapshot. Only the window thread changes the active target.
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
	public void update(long hwnd, boolean suppress, Consumer<Boolean> sdlCapsLock, Runnable discardQueuedPresses) {
		if (hook != null && hook.status == HookStatus.EXITED) {
			hook = null;
			invalidate();
			recordHookFailure();
		}
		if (window != null && Pointer.nativeValue(window) != hwnd) {
			stopHook();
			loseFocus();
			controls.RemoveWindowSubclass(window, windowProc, null);
			window = null;
		}
		if (hwnd == 0 || hook == null && !canStartHook()) {
			return;
		}
		if (window == null) {
			Pointer handle = Pointer.createConstant(hwnd);
			if (controls.SetWindowSubclass(handle, windowProc, null, null) == 0) {
				LOG.warning("Caps Lock window subclass installation failed");
				recordHookFailure();
				return;
			}
			window = handle;
			hasFocus = handle.equals(user.GetFocus());
		}
		this.sdlCapsLock = sdlCapsLock;
		this.discardQueuedPresses = discardQueuedPresses;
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

	private boolean canStartHook() {
		return hookFailures < MAX_HOOK_FAILURES && (hookFailures == 0 || System.nanoTime() - retryAt >= 0);
	}

	private void recordHookFailure() {
		hookFailures++;
		retryAt = System.nanoTime() + RETRY_DELAY;
		if (hookFailures == MAX_HOOK_FAILURES) {
			LOG.warning("Caps Lock hook retry limit reached");
		}
	}

	private void publishTarget() {
		if (target == null && suppress && hook != null && hook.status != HookStatus.EXITED && windowFocused()) {
			target = new Target(window, delivery.generation(), focusGeneration, sdlCapsLock != null);
		}
	}

	@Override
	public boolean windowFocused() {
		return window == null || hasFocus && focused(window);
	}

	@Override
	public boolean legacyPressCurrent(long eventNanos) {
		return windowFocused() && (focusLostAt < 0
				|| WindowsCapsLock.postedAfterFocusLoss(eventNanos, focusLostAt, kernel.GetTickCount64()));
	}

	private boolean focused(Pointer hwnd) {
		return hwnd.equals(user.GetFocus()) && hwnd.equals(user.GetForegroundWindow());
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

	private void loseFocus() {
		hasFocus = false;
		focusGeneration++;
		invalidate();
		discardSentPresses();
	}

	private void discardSentPresses() {
		if (sentPress) {
			sentPress = false;
			focusLostAt = kernel.GetTickCount64();
			if (discardQueuedPresses != null) {
				discardQueuedPresses.run();
			}
		}
	}

	private Pointer windowMessage(Pointer hwnd, int message, Pointer wParam, Pointer lParam, Pointer id, Pointer data) {
		if (message == inputMessage) {
			int generation = (int) Pointer.nativeValue(wParam);
			int flags = (int) Pointer.nativeValue(lParam);
			if (flags < 0) {
				release(delivery.release(generation));
			} else if (target != null && hook.status == HookStatus.INSTALLED
					&& delivery.press(generation, windowFocused(), flags)) {
				sentPress = true;
				sendDown(hwnd, lParam);
			}
			return null;
		}
		if (message == WM_KILLFOCUS) {
			// A queued press belongs to the old focus, even if the same HWND regains focus before dispatch.
			loseFocus();
		} else if (message == WM_SETFOCUS) {
			hasFocus = true;
			publishTarget();
		} else if (message == WM_NCDESTROY) {
			stopHook();
			hasFocus = false;
			focusGeneration++;
			target = null;
			delivery.invalidate();
			discardSentPresses();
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

	private enum HookStatus {
		STARTING, INSTALLED, EXITED
	}

	private final class Hook {
		// JNA holds a weak reference to the callback. Keep it alive for the lifetime of the hook.
		private final KeyboardProc callback = this::key;
		private volatile boolean stopping;
		private volatile HookStatus status = HookStatus.STARTING;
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
					if (handle == null) {
						LOG.warning("Caps Lock hook installation failed (Win32 error " + Native.getLastError() + ")");
						return;
					}
					status = HookStatus.INSTALLED;
					LOG.fine("Caps Lock hook installed");
					// GetMessage also dispatches the sent messages carrying low-level hook callbacks.
					while (!stopping) {
						int result = user.GetMessageW(message, null, 0, 0);
						if (result <= 0) {
							if (!stopping) {
								LOG.warning(result == 0 ? "Caps Lock hook worker received an unexpected quit message"
										: "Caps Lock hook message loop failed (Win32 error " + Native.getLastError() + ")");
							}
							break;
						}
					}
				}
			} catch (RuntimeException | LinkageError failure) {
				LOG.log(Level.WARNING, "Caps Lock hook worker failed", failure);
			} finally {
				threadId = 0;
				try {
					if (handle != null) {
						user.UnhookWindowsHookEx(handle);
					}
				} finally {
					status = HookStatus.EXITED;
				}
			}
		}

		private Pointer key(int code, Pointer message, Pointer data) {
			if (code == 0 && !stopping && data.getInt(0) == VK_CAPITAL) {
				int flags = data.getInt(8);
				Pointer foreground = user.GetForegroundWindow();
				Target pressed = pressedIn;
				if (pressed != null && (pressed.focusGeneration != focusGeneration || !pressed.window.equals(foreground))) {
					pressedIn = null;
					pressed = null;
				}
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
					// Keep ownership through context changes within the same foreground focus.
					return handled;
				} else if (!down) {
					down = true;
					Target current = target;
					if (current != null && current.focusGeneration == focusGeneration && current.window.equals(foreground)) {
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
		final int focusGeneration;
		final boolean sdl;

		Target(Pointer window, int generation, int focusGeneration, boolean sdl) {
			this.window = window;
			this.generation = Pointer.createConstant(generation);
			this.focusGeneration = focusGeneration;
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
		long GetTickCount64();
		Pointer GetModuleHandleW(Pointer name);
	}
}
