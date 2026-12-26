package org.agent.router;

import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.agent.http.HttpResponseWriter;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.util.CharsetUtil;

public final class RouterHandler extends SimpleChannelInboundHandler<FullHttpRequest> {
    private static final Logger LOGGER = Logger.getLogger(RouterHandler.class.getName());
    private static final String TEXT_CONTENT_TYPE = "text/plain; charset=UTF-8";

    private final Route routes;

    public RouterHandler(Route routes) {
        this.routes = routes;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        boolean keepAlive = HttpUtil.isKeepAlive(request);
        String path = new QueryStringDecoder(request.uri()).path();
        RouteHandler handler = routes.getRoute(request.method(), path);

        if (handler == null) {
            if (routes.hasPath(path)) {
                HttpResponseWriter.sendResponse(
                        ctx, keepAlive, HttpResponseStatus.METHOD_NOT_ALLOWED,
                        TEXT_CONTENT_TYPE, "Method not allowed\n".getBytes(CharsetUtil.UTF_8),
                        Map.of(HttpHeaderNames.ALLOW.toString(), routes.allowedMethods(path)));
            } else {
                sendError(ctx, keepAlive, HttpResponseStatus.NOT_FOUND, "Not found\n");
            }
            return;
        }

        try {
            handler.handle(ctx, request);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Request handler failed for " + request.method() + " " + path, e);
            sendError(ctx, keepAlive, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    "Internal server error\n");
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOGGER.log(Level.SEVERE, "Unhandled error in router", cause);
        ctx.close();
    }

    private static void sendError(
            ChannelHandlerContext ctx,
            boolean keepAlive,
            HttpResponseStatus status,
            String message) {
        HttpResponseWriter.sendResponse(
                ctx, keepAlive, status, TEXT_CONTENT_TYPE, message.getBytes(CharsetUtil.UTF_8));
    }
}
