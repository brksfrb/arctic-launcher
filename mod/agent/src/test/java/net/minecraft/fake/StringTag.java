package net.minecraft.fake;

import java.io.DataOutput;
import java.io.IOException;

/** Like an NBT string: names put in these go to servers and must stay plain. */
public class StringTag {
	public final String value;

	public StringTag(String value) {
		this.value = value;
	}

	public void write(DataOutput out) throws IOException {
		out.writeUTF(value);
	}
}
