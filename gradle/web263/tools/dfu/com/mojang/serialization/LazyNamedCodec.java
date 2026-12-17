package com.mojang.serialization;

import com.mojang.datafixers.util.Pair;

public final class LazyNamedCodec<A> implements Codec<A> {
    private final Encoder<A> encoder;
    private final Decoder<A> decoder;
    private final Object source;
    private final String suffix;

    private LazyNamedCodec(Encoder<A> encoder, Decoder<A> decoder, Object source, String suffix) {
        this.encoder = encoder;
        this.decoder = decoder;
        this.source = source;
        this.suffix = suffix;
    }

    public static <A> Codec<A> of(Encoder<A> encoder, Decoder<A> decoder) {
        return new LazyNamedCodec<>(encoder, decoder, null, null);
    }

    public static <A> Codec<A> of(Encoder<A> encoder, Decoder<A> decoder, Object source, String suffix) {
        return new LazyNamedCodec<>(encoder, decoder, source, suffix);
    }

    @Override
    public <T> DataResult<Pair<A, T>> decode(DynamicOps<T> ops, T input) {
        return decoder.decode(ops, input);
    }

    @Override
    public <T> DataResult<T> encode(A input, DynamicOps<T> ops, T prefix) {
        return encoder.encode(input, ops, prefix);
    }

    @Override
    public String toString() {
        if (suffix != null) {
            return source.toString() + suffix;
        }
        return "Codec[" + encoder + " " + decoder + "]";
    }
}
