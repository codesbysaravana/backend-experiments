package org.agent.http;

import java.util.Map;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;

public final class HttpResponseWriter {
    private HttpResponseWriter() {}

    public static void sendResponse(
            ChannelHandlerContext ctx,
            boolean keepAlive,
            HttpResponseStatus status,
            String contentType,
            byte[] body) {
        sendResponse(ctx, keepAlive, status, contentType, body, Map.of());
    }

    public static void sendResponse(
            ChannelHandlerContext ctx,
            boolean keepAlive,
            HttpResponseStatus status,
            String contentType,
            byte[] body,
            Map<String, String> additionalHeaders) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(body));

        response.headers()
                .set(HttpHeaderNames.CONTENT_TYPE, contentType)
                .setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);

        additionalHeaders.forEach(response.headers()::set);
        HttpUtil.setKeepAlive(response, keepAlive);

        var write = ctx.writeAndFlush(response);
        if (!keepAlive) {
            write.addListener(ChannelFutureListener.CLOSE);
        }
    }
}
