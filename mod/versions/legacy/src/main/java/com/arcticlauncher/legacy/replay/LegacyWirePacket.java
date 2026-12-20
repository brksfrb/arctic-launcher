package com.arcticlauncher.legacy.replay;
//#if MC < 1.8
/**
 * A received packet's bytes as they came off the wire (1.7.10, while recording). Some 1.7.10
 * packets can't write themselves back once read: chunks keep their compressed data in a shared
 * buffer the next one overwrites, and mob and player spawns keep their entity data as a list the
 * writer doesn't use. The recording takes these bytes instead (added by ReplayWirePacketMixin).
 */
public interface LegacyWirePacket {
	byte[] arctic$wire();

	void arctic$wire(byte[] bytes);
}
//#endif
