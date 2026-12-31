package com.example.addon.modules.crash;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * A client-encodable custom plugin-channel payload with an arbitrary raw body.
 *
 * Used by channel-flood's CUSTOM_PAYLOAD mode (review criterion 2:
 * "valid header, malformed body"). The outbound play C2S encoder is keyed to
 * registered payload types, so to send a custom-channel packet at all we must
 * register an encoder for it — done once at addon init via
 * PayloadTypeRegistry.playC2S(). Once registered, we can ship a valid channel
 * header (Id) with a body of any size/content, which the SERVER must then decode
 * and dispatch safely.
 *
 * The codec writes the raw bytes verbatim (no length prefix it controls), so the
 * body can be oversized or garbage relative to whatever the receiving channel
 * handler expects — exactly the "passes the channel demux, breaks the handler"
 * surface.
 */
public record MalformedPayload(byte[] body) implements CustomPacketPayload {
    public static final CustomPacketPayload.Type<MalformedPayload> ID =
        new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("acaudit", "fuzz"));

    public static final StreamCodec<RegistryFriendlyByteBuf, MalformedPayload> CODEC = StreamCodec.ofMember(
        (value, buf) -> buf.writeBytes(value.body),
        buf -> {
            byte[] b = new byte[buf.readableBytes()];
            buf.readBytes(b);
            return new MalformedPayload(b);
        }
    );

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() { return ID; }
}
