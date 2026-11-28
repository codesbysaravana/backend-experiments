package org.example.handlers;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.example.router.RouteHandler;
import org.example.router.Router;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.QueryStringDecoder;

//importing and initalizing router
@ChannelHandler.Sharable
public class DispatcherHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Router router;

    public DispatcherHandler(Router router) {
        this.router = router;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
        String path = new QueryStringDecoder(req.uri()).path();
        RouteHandler route = router.getHandler(req.method(), path);

        if (route == null) {
            sendResponse(ctx, HttpResponseStatus.NOT_FOUND, "Not Found");
            return;
        }

        // Netty auto-releases req; retain it before moving to a virtual thread!
        req.retain();
        executor.submit(() -> {
            try {
                route.handle(ctx, req);
            } catch (Exception e) {
                sendResponse(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Internal Server Error");
            } finally {
                req.release();
            }
        });
    }

    private void sendResponse(ChannelHandlerContext ctx, HttpResponseStatus status, String message) {
        FullHttpResponse res = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                status,
                Unpooled.copiedBuffer(message, StandardCharsets.UTF_8)
        );
        res.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=UTF-8");
        res.headers().set(HttpHeaderNames.CONTENT_LENGTH, res.content().readableBytes());
        ctx.writeAndFlush(res);
    }
}
