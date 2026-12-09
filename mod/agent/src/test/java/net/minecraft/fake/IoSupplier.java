package net.minecraft.fake;

import java.io.IOException;

/** Like 1.19.3+ IoSupplier. */
public interface IoSupplier<T> {
	T get() throws IOException;
}
