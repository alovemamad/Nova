package io.nekohasekai.libbox;
public interface LocalDNSTransport { boolean raw(); void lookup(ExchangeContext ctx, String network, String domain) throws Exception; void exchange(ExchangeContext ctx, byte[] message) throws Exception; }
