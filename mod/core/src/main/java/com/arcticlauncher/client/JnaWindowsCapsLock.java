package com.arcticlauncher.client;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Suppress the physical input before Windows changes its lock state. */
final class JnaWindowsCapsLock implements WindowsCapsLock.Backend {
	private static final Logger LOG = Logger.getLogger(JnaWindowsCapsLock.class.getName());
	private static final int MAX_HOOK_FAILURES = 3;
	private static final long RETRY_DELAY = TimeUnit.SECONDS.toNanos(1);
	private static final long HOOK_LEASE = TimeUnit.SECONDS.toNanos(2);
	private static final int FOCUS_CHECK_MILLIS = 25;
	private static final int WH_KEYBOARD_LL = 13;
	private static final int VK_CAPITAL = 0x14;
	private static final int VK_CONTROL = 0x11;
	private static final int VK_F = 0x46;
	private static final int WM_KEYDOWN = 0x100;
	private static final int WM_KEYUP = 0x101;
	private static final int WM_SYSKEYDOWN = 0x104;
	private static final int WM_SYSKEYUP = 0x105;
	private static final int WM_SETFOCUS = 0x07;
	private static final int WM_KILLFOCUS = 0x08;
	private static final int WM_QUIT = 0x12;
	private static final int WM_ACTIVATEAPP = 0x1c;
	private static final int WM_NCDESTROY = 0x82;
	private static final int WM_TIMER = 0x113;
	private static final int KEY_UP = 0xc0000000;
	private static final int KEY_REPEAT = 0x40000000;
	private static final int LLKHF_UP = 0x80;
	private final Pointer handled = Pointer.createConstant(1);
	private final Pointer capsKey = Pointer.createConstant(VK_CAPITAL);
	private final Pointer toggleRepair = Pointer.createConstant(0x4152434c);
	private final User32 user = (User32) Native.loadLibrary("user32", User32.class);
	private final Kernel32 kernel = (Kernel32) Native.loadLibrary("kernel32", Kernel32.class);
	private final Comctl32 controls = (Comctl32) Native.loadLibrary("comctl32", Comctl32.class);
	private final int inputMessage = user.RegisterWindowMessageW(new WString("Arctic Caps Lock input")); // i18n-ignore: internal Win32 window message name
	// Keep the window callback alive as long as it is installed. It runs on the window thread.
	private final SubclassProc windowProc = this::windowMessage;
	private final WindowsCapsLock.Delivery delivery = new WindowsCapsLock.Delivery();
	private final ArrayDeque<Boolean> physicalPresses = new ArrayDeque<>();
	private Pointer window;
	private Consumer<Boolean> sdlCapsLock;
	private Runnable discardQueuedEvents;
	private WindowsCapsLock.LegacyKey legacyKey;
	private volatile CapsLock.Context context = CapsLock.Context.SHORTCUTS;
	private volatile boolean searchCanOpen;
	private volatile boolean bound;
	private boolean hasFocus;
	private boolean sentPress;
	private boolean physicalDown;
	private boolean restoreOnRelease;
	private boolean synthetic;
	private Memory toggleInput;
	private int legacySequence;
	private Hook hook;
	private int hookFailures;
	private long retryAt;
	private volatile int focusGeneration = 1;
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
	public void update(long hwnd, CapsLock.Context context, boolean bound, boolean searchCanOpen, Consumer<Boolean> sdlCapsLock,
			Runnable discardQueuedEvents, WindowsCapsLock.LegacyKey legacyKey) {
		if (window != null && Pointer.nativeValue(window) != hwnd) {
			loseFocus();
			discardSentEvents();
			controls.RemoveWindowSubclass(window, windowProc, null);
			window = null;
		}
		if (hwnd == 0) {
			return;
		}
		if (window == null) {
			if (!canStartHook()) {
				return;
			}
			Pointer handle = Pointer.createConstant(hwnd);
			if (controls.SetWindowSubclass(handle, windowProc, null, null) == 0) {
				LOG.warning("Caps Lock window subclass installation failed");
				recordHookFailure();
				return;
			}
			window = handle;
			hasFocus = focused(handle);
		}
		this.sdlCapsLock = sdlCapsLock;
		this.discardQueuedEvents = discardQueuedEvents;
		this.legacyKey = legacyKey;
		this.context = context;
		this.bound = bound;
		this.searchCanOpen = searchCanOpen;
		if (hasFocus && !focused(window)) {
			loseFocus();
			discardSentEvents();
		} else if (!hasFocus && focused(window)) {
			hasFocus = true;
		}
		updateHook();
	}

	private void updateHook() {
		if (hook != null && hook.status == HookStatus.EXITED) {
			boolean failed = !hook.stopping;
			hook = null;
			if (failed) {
				invalidate();
				recordHookFailure();
			} else if (hasFocus) {
				// The worker saw the foreground change before the window processed its focus messages.
				loseFocus();
				discardSentEvents();
				hasFocus = focused(window);
			}
		}
		if (!context.needsHook(bound) || !windowFocused()) {
			stopHook();
			invalidate();
			return;
		}
		if (!context.suppressToggle(bound, true)) {
			target = null;
		}
		if (hook != null) {
			Target failed = hook.failedRelease.getAndSet(null);
			if (failed != null) {
				release(delivery.release(failed.generationValue));
			}
		}
		if (hook == null && canStartHook()) {
			hook = new Hook(window);
			publishTarget();
			hook.start();
		} else {
			publishTarget();
		}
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
		if (target == null && context.suppressToggle(bound, true) && hook != null
				&& hook.status != HookStatus.EXITED && windowFocused()) {
			target = new Target(window, delivery.generation(), focusGeneration, sdlCapsLock != null);
		}
	}

	@Override
	public boolean windowFocused() {
		return window == null || hasFocus && focused(window);
	}

	@Override
	public int focusGeneration() {
		return focusGeneration;
	}

	@Override
	public void searchKeyProcessed() {
		if (hook != null) {
			hook.inputOrder.searchKeyProcessed();
		}
	}

	@Override
	public void pressProcessed(CapsLock.Context inputContext) {
		boolean physical = Boolean.TRUE.equals(physicalPresses.poll());
		if (WindowsCapsLock.InputOrder.restoreCaptureToggle(inputContext, physical, windowFocused())) {
			if (physicalDown || user.GetAsyncKeyState(VK_CAPITAL) < 0) {
				restoreOnRelease = true;
			} else {
				restoreToggle();
			}
		}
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
		stopHook();
		invalidate();
		focusGeneration++;
		physicalDown = false;
		restoreOnRelease = false;
		physicalPresses.clear();
	}

	private void discardSentEvents() {
		if (sentPress) {
			sentPress = false;
			if (discardQueuedEvents != null) {
				discardQueuedEvents.run();
			}
		}
	}

	private Pointer windowMessage(Pointer hwnd, int message, Pointer wParam, Pointer lParam, Pointer id, Pointer data) {
		if (message == inputMessage) {
			int generation = (int) pointerValue(wParam);
			int flags = (int) pointerValue(lParam);
			if (flags < 0) {
				release(delivery.release(generation));
			} else if (hook != null && hook.status == HookStatus.INSTALLED
					&& delivery.press(generation, windowFocused(), flags)) {
				sentPress = true;
				queuePress(false);
				synthetic = true;
				try {
					sendDown(hwnd, lParam);
				} finally {
					synthetic = false;
				}
			}
			return null;
		}
		if (message == WM_KILLFOCUS || message == WM_NCDESTROY
				|| message == WM_ACTIVATEAPP && pointerValue(wParam) == 0) {
			// A queued press belongs to the old focus, even if the same HWND regains focus before dispatch.
			loseFocus();
			if (message == WM_NCDESTROY) {
				controls.RemoveWindowSubclass(hwnd, windowProc, id);
				window = null;
			}
			Pointer result = controls.DefSubclassProc(hwnd, message, wParam, lParam);
			discardSentEvents();
			return result;
		} else if (message == WM_SETFOCUS) {
			hasFocus = true;
			updateHook();
		} else if (capsKey.equals(wParam) && !synthetic && (message == WM_KEYDOWN || message == WM_SYSKEYDOWN
				|| message == WM_KEYUP || message == WM_SYSKEYUP)) {
			if (toggleRepair.equals(user.GetMessageExtraInfo())) {
				if (sdlCapsLock != null) {
					sdlCapsLock.accept((user.GetKeyState(VK_CAPITAL) & 1) != 0);
				}
				return null;
			}
			if (message == WM_KEYDOWN || message == WM_SYSKEYDOWN) {
				if ((pointerValue(lParam) & KEY_REPEAT) == 0) {
					physicalDown = true;
					queuePress(true);
				}
			} else {
				physicalDown = false;
				if (restoreOnRelease) {
					restoreOnRelease = false;
					restoreToggle();
				}
			}
		}
		return controls.DefSubclassProc(hwnd, message, wParam, lParam);
	}

	private static long pointerValue(Pointer value) {
		// JNA 3.4.0 passes zero as null and nativeValue dereferences it.
		return value == null ? 0 : Pointer.nativeValue(value);
	}

	private void queuePress(boolean physical) {
		// Native input can be cancelled by another mod before it reaches the game callback.
		if (physicalPresses.size() == 32) {
			physicalPresses.remove();
		}
		physicalPresses.add(physical);
	}

	private void restoreToggle() {
		if (!windowFocused()) {
			return;
		}
		// The click selected a binding after Windows had already admitted the physical Caps Lock down.
		// Restore its toggle on the physical up. Mark the repair so it can't reach a game screen.
		int size = Native.POINTER_SIZE == 8 ? 40 : 28;
		int keyboard = Native.POINTER_SIZE == 8 ? 8 : 4;
		int extraInfo = Native.POINTER_SIZE == 8 ? 16 : 12;
		if (toggleInput == null) {
			toggleInput = new Memory(2L * size);
			toggleInput.clear();
			for (int offset = 0; offset < 2 * size; offset += size) {
				toggleInput.setInt(offset, 1); // INPUT_KEYBOARD
				toggleInput.setShort(offset + keyboard, (short) VK_CAPITAL);
				toggleInput.setPointer(offset + keyboard + extraInfo, toggleRepair);
			}
			toggleInput.setInt(size + keyboard + 4, 2); // KEYEVENTF_KEYUP
		}
		user.SendInput(2, toggleInput, size);
	}

	private void sendDown(Pointer hwnd, Pointer flags) {
		if (legacyKey != null) {
			legacyKey.send(true, WindowsCapsLock.legacyEventMillis(focusGeneration, legacySequence++));
			return;
		}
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
		if (downFlags == 0) {
			return;
		}
		if (legacyKey != null) {
			legacyKey.send(false, WindowsCapsLock.legacyEventMillis(focusGeneration, legacySequence++));
		} else {
			synthetic = true;
			try {
				user.SendMessageW(window, WM_KEYUP, capsKey, Pointer.createConstant(downFlags | KEY_UP));
			} finally {
				synthetic = false;
			}
		}
	}

	private enum HookStatus {
		STARTING, INSTALLED, EXITED
	}

	private final class Hook {
		// JNA holds a weak reference to the callback. Keep it alive for the lifetime of the hook.
		private final KeyboardProc callback = this::key;
		private final Pointer hwnd;
		private final AtomicReference<Pointer> handle = new AtomicReference<>();
		private final WindowsCapsLock.InputOrder inputOrder = new WindowsCapsLock.InputOrder();
		private volatile boolean stopping;
		private volatile HookStatus status = HookStatus.STARTING;
		private volatile int threadId;
		private final AtomicReference<Target> failedRelease = new AtomicReference<>();
		private boolean down;
		private boolean fDown;
		private boolean callbackSeen;
		private Target pressedIn;

		Hook(Pointer hwnd) {
			this.hwnd = hwnd;
		}

		void start() {
			Thread worker = new Thread(this::run, "Arctic Caps Lock");
			worker.setDaemon(true);
			worker.start();
		}

		void stop() {
			stopping = true;
			unhook();
			int id = threadId;
			if (id != 0) {
				user.PostThreadMessageW(id, WM_QUIT, null, null);
			}
		}

		private boolean unhook() {
			Pointer previous = handle.getAndSet(null);
			return previous == null || user.UnhookWindowsHookEx(previous) != 0;
		}

		private boolean install() {
			if (stopping || !hwnd.equals(user.GetForegroundWindow())) {
				stopping = true;
				return false;
			}
			Pointer installed = user.SetWindowsHookExW(WH_KEYBOARD_LL, callback, kernel.GetModuleHandleW(null), 0);
			if (installed == null) {
				LOG.warning("Caps Lock hook installation failed (Win32 error " + Native.getLastError() + ")");
				return false;
			}
			handle.set(installed);
			if (stopping || !hwnd.equals(user.GetForegroundWindow())) {
				stopping = true;
				unhook();
				return false;
			}
			status = HookStatus.INSTALLED;
			return true;
		}

		private void run() {
			Pointer timer = null;
			try {
				// MSG fits on Win32 and Win64. PeekMessage creates the worker's message queue.
				Memory message = new Memory(64);
				user.PeekMessageW(message, null, 0, 0, 0);
				threadId = kernel.GetCurrentThreadId();
				// A capture can start after Windows admitted the physical down.
				down = user.GetAsyncKeyState(VK_CAPITAL) < 0;
				timer = user.SetTimer(null, null, FOCUS_CHECK_MILLIS, null);
				if (timer == null || !install()) {
					return;
				}
				long renewAt = System.nanoTime() + HOOK_LEASE;
				// GetMessage dispatches the sent messages carrying low-level hook callbacks.
				while (!stopping) {
					int result = user.GetMessageW(message, null, WM_TIMER, WM_TIMER);
					if (result <= 0) {
						if (!stopping) {
							LOG.warning(result == 0 ? "Caps Lock hook worker received an unexpected quit message"
									: "Caps Lock hook message loop failed (Win32 error " + Native.getLastError() + ")");
						}
						break;
					}
					if (!hwnd.equals(user.GetForegroundWindow())) {
						stopping = true;
						break;
					}
					long now = System.nanoTime();
					if (now - renewAt >= 0) {
						if (!callbackSeen && !renew()) {
							break;
						}
						callbackSeen = false;
						renewAt = now + HOOK_LEASE;
					}
				}
			} catch (RuntimeException | LinkageError failure) {
				LOG.log(Level.WARNING, "Caps Lock hook worker failed", failure);
			} finally {
				threadId = 0;
				try {
					unhook();
					if (timer != null) {
						user.KillTimer(null, timer);
					}
				} finally {
					status = HookStatus.EXITED;
				}
			}
		}

		private boolean renew() {
			// Win32 gives no notification when it times out an LL hook. Reinstall after an idle lease.
			if (!unhook()) {
				if (pressedIn != null) {
					failedRelease.set(pressedIn);
				}
				pressedIn = null;
				down = false;
				fDown = false;
				inputOrder.clear();
			}
			return install();
		}

		private Pointer key(int code, Pointer message, Pointer data) {
			if (code != 0 || stopping) {
				return user.CallNextHookEx(null, code, message, data);
			}
			if (!hwnd.equals(user.GetForegroundWindow())) {
				// Foreground can change before the game thread receives WM_KILLFOCUS.
				stopping = true;
				unhook();
				return user.CallNextHookEx(null, code, message, data);
			}
			callbackSeen = true;
			int key = data.getInt(0);
			if (key == VK_F) {
				boolean pressed = (data.getInt(8) & LLKHF_UP) == 0;
				if (pressed && !fDown && searchCanOpen && user.GetAsyncKeyState(VK_CONTROL) < 0) {
					inputOrder.searchKeyQueued();
				}
				fDown = pressed;
			} else if (key == VK_CAPITAL && !toggleRepair.equals(data.getPointer(16))) {
				int flags = data.getInt(8);
				Target pressed = pressedIn;
				if (pressed != null && pressed.focusGeneration != focusGeneration) {
					pressedIn = null;
					pressed = null;
				}
				if ((flags & LLKHF_UP) != 0) {
					down = false;
					pressedIn = null;
					if (pressed != null) {
						if (!post(pressed, KEY_UP)) {
							failedRelease.set(pressed);
						}
						return handled;
					}
				} else if (pressed != null) {
					// Keep ownership through context changes within the same foreground focus.
					return handled;
				} else if (!down) {
					down = true;
					Target current = target;
					if (current != null && current.focusGeneration == focusGeneration && hwnd.equals(current.window)
							&& inputOrder.suppress(context, bound, true) && !stopping) {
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
		final int generationValue;
		final int focusGeneration;
		final boolean sdl;

		Target(Pointer window, int generation, int focusGeneration, boolean sdl) {
			this.window = window;
			this.generation = Pointer.createConstant(generation);
			this.generationValue = generation;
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
		short GetAsyncKeyState(int key);
		Pointer GetMessageExtraInfo();
		int SendInput(int count, Pointer inputs, int inputSize);
		int RegisterWindowMessageW(WString name);
		Pointer SendMessageW(Pointer hwnd, int message, Pointer wParam, Pointer lParam);
		int PostMessageW(Pointer hwnd, int message, Pointer wParam, Pointer lParam);
		int PostThreadMessageW(int thread, int message, Pointer wParam, Pointer lParam);
		int PeekMessageW(Pointer msg, Pointer hwnd, int min, int max, int flags);
		int GetMessageW(Pointer msg, Pointer hwnd, int min, int max);
		Pointer SetTimer(Pointer hwnd, Pointer id, int millis, Pointer callback);
		int KillTimer(Pointer hwnd, Pointer id);
	}

	public interface Kernel32 extends StdCallLibrary {
		int GetCurrentThreadId();
		Pointer GetModuleHandleW(Pointer name);
	}
}
