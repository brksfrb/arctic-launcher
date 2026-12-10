package com.mojang.authlib.properties;

/** Stand-in for authlib's Property (record accessors, as in authlib 6+). */
public final class Property {
	private final String name;
	private final String value;
	private final String signature;

	public Property(String name, String value) {
		this(name, value, null);
	}

	public Property(String name, String value, String signature) {
		this.name = name;
		this.value = value;
		this.signature = signature;
	}

	public String name() {
		return name;
	}

	public String value() {
		return value;
	}

	public String signature() {
		return signature;
	}
}
