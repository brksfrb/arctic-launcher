package com.arcticlauncher.legacy.mixin;
//#if MC < 1.8
import com.arcticlauncher.legacy.replay.LegacyWirePacket;
import net.minecraft.network.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Somewhere for a received packet to keep its bytes from the wire (see LegacyWirePacket). */
@Mixin(Packet.class)
abstract class ReplayWirePacketMixin implements LegacyWirePacket {
	@Unique
	private byte[] arctic$wire;

	@Override
	public byte[] arctic$wire() {
		return arctic$wire;
	}

	@Override
	public void arctic$wire(byte[] bytes) {
		arctic$wire = bytes;
	}
}
//#endif
