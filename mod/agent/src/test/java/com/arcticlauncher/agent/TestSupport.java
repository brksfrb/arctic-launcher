package com.arcticlauncher.agent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

final class TestSupport {
	static final String SERVER = "https://arctic.test";
	static final String SKIN = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
	static final String CAPE = "cccccccccccccccccccccccccccccccccccccccc";
	static final String ANIMATED = "dddddddddddddddddddddddddddddddddddddddd";

	private TestSupport() {}

	static final class ManualClock implements Looks.Clock {
		long now = 1_000_000;

		@Override
		public long now() {
			return now;
		}
	}

	/** Answers from a map; can be made to fail. */
	static final class FakeSource implements Looks.Source {
		final Map<UUID, Looks.Look> looks = new HashMap<UUID, Looks.Look>();
		final AtomicInteger requests = new AtomicInteger();
		final AtomicInteger capeChecks = new AtomicInteger();
		volatile boolean failing;
		/** The next this many requests fail. */
		final AtomicInteger failNext = new AtomicInteger();
		/** Fails with this HTTP status (0: no). */
		volatile int status;

		@Override
		public Map<UUID, Looks.Look> fetch(Collection<UUID> players) throws IOException {
			requests.incrementAndGet();
			if (status != 0) {
				throw new Looks.HttpStatusException(status);
			}
			if (failing || failNext.getAndDecrement() > 0) {
				throw new IOException("offline");
			}
			Map<UUID, Looks.Look> out = new HashMap<UUID, Looks.Look>();
			for (UUID id : players) {
				if (looks.containsKey(id)) {
					out.put(id, looks.get(id));
				}
			}
			return out;
		}

		@Override
		public boolean plainCape(String hash) {
			capeChecks.incrementAndGet();
			return !hash.equals(ANIMATED);
		}
	}

	static byte[] classBytes(Class<?> c) throws IOException {
		InputStream in = c.getResourceAsStream("/" + c.getName().replace('.', '/') + ".class");
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buf = new byte[4096];
		int r;
		while ((r = in.read(buf)) >= 0) {
			out.write(buf, 0, r);
		}
		in.close();
		return out.toByteArray();
	}

	/** Defines {@code bytes} as {@code name} in a fresh loader; everything else comes from the test's loader. */
	static Class<?> define(final String name, final byte[] bytes) throws ClassNotFoundException {
		ClassLoader loader = new ClassLoader(TestSupport.class.getClassLoader()) {
			@Override
			protected synchronized Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
				if (n.equals(name)) {
					Class<?> c = findLoadedClass(n);
					return c != null ? c : defineClass(n, bytes, 0, bytes.length);
				}
				return super.loadClass(n, resolve);
			}
		};
		return Class.forName(name, true, loader);
	}

	/** Defines all these classes (name → bytes) in one fresh loader; returns that loader. */
	static ClassLoader defineAll(final java.util.Map<String, byte[]> classes) {
		return new ClassLoader(TestSupport.class.getClassLoader()) {
			@Override
			protected synchronized Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
				byte[] bytes = classes.get(n);
				if (bytes != null) {
					Class<?> c = findLoadedClass(n);
					return c != null ? c : defineClass(n, bytes, 0, bytes.length);
				}
				return super.loadClass(n, resolve);
			}
		};
	}

	/** Runs {@code body} on a thread with this name and waits for it. */
	static <T> T onThread(String threadName, final java.util.concurrent.Callable<T> body) throws Exception {
		final Object[] result = new Object[1];
		final Throwable[] failure = new Throwable[1];
		Thread t = new Thread(new Runnable() {
			@Override
			public void run() {
				try {
					result[0] = body.call();
				} catch (Throwable e) {
					failure[0] = e;
				}
			}
		}, threadName);
		t.start();
		t.join();
		if (failure[0] != null) {
			throw new AssertionError(failure[0]);
		}
		@SuppressWarnings("unchecked")
		T out = (T) result[0];
		return out;
	}
}
