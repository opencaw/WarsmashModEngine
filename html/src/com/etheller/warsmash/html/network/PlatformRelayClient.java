package com.etheller.warsmash.html.network;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.teavm.jso.JSBody;
import org.teavm.jso.typedarrays.Int8Array;

import net.warsmash.networking.udp.OrderedUdpClientListener;
import net.warsmash.networking.udp.OrderedUdpCommuncation;

/**
 * Ordered Warsmash transport over the platform WebSocket.
 *
 * <p>The main thread owns the authenticated WebSocket. This worker-side
 * transport only posts binary frames to the main thread and receives binary
 * frames back via {@code wewar-net-frame}. Warsmash's existing
 * {@link OrderedUdpCommuncation} sequence/replay wrapper remains intact, so
 * the higher-level {@code WarsmashClient} protocol is unchanged.
 */
public final class PlatformRelayClient extends OrderedUdpCommuncation {
	private static PlatformRelayClient active;

	public PlatformRelayClient(final OrderedUdpClientListener appListener) {
		super(appListener);
		active = this;
	}

	public static void receive(final Int8Array array) {
		final PlatformRelayClient client = active;
		if (client == null) {
			return;
		}
		final byte[] bytes = int8ArrayToBytes(array);
		if (bytes.length == 0) {
			return;
		}
		client.parse(ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN));
	}

	@Override
	protected void trySend(final ByteBuffer data) {
		final int len = data.remaining();
		if (len == 0) {
			return;
		}
		final byte[] copy = new byte[len];
		data.duplicate().get(copy);
		jsPostSend(bytesToInt8Array(copy));
	}

	@JSBody(params = { "bytes" }, script = "self.postMessage({kind:'wewar-net-send', bytes: bytes});")
	private static native void jsPostSend(Int8Array bytes);

	private static byte[] int8ArrayToBytes(final Int8Array arr) {
		if (arr == null) {
			return new byte[0];
		}
		final int n = arr.getLength();
		final byte[] out = new byte[n];
		for (int i = 0; i < n; i++) {
			out[i] = arr.get(i);
		}
		return out;
	}

	private static Int8Array bytesToInt8Array(final byte[] bytes) {
		if (bytes == null) {
			return Int8Array.create(0);
		}
		final Int8Array arr = Int8Array.create(bytes.length);
		for (int i = 0; i < bytes.length; i++) {
			arr.set(i, bytes[i]);
		}
		return arr;
	}
}
