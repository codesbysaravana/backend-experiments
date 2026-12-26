package org.agent.inference.server;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletionException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.util.CharsetUtil;

import org.agent.http.HttpResponseWriter;
import org.agent.inference.model.InferenceRequest;
import org.agent.inference.scheduler.InferenceScheduler;

public final class InferenceHttpServer implements AutoCloseable {
    private static final String TEXT_CONTENT_TYPE = "text/plain; charset=UTF-8";
    private static final String JSON_CONTENT_TYPE = "application/json; charset=UTF-8";

    private final InferenceScheduler scheduler;
    private final ObjectMapper mapper = new ObjectMapper();
    private final NioEventLoopGroup bossGroup = new NioEventLoopGroup(1);
    private final NioEventLoopGroup workerGroup = new NioEventLoopGroup(2);
    private final Channel serverChannel;
    private final int port;

    public InferenceHttpServer(InferenceScheduler scheduler) throws InterruptedException {
        this(scheduler, 0);
    }

    public InferenceHttpServer(InferenceScheduler scheduler, int port) throws InterruptedException {
        this.scheduler = scheduler;
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast(new HttpServerCodec())
                                .addLast(new HttpObjectAggregator(65_536))
                                .addLast(new Handler());
                    }
                });

        this.serverChannel = bootstrap.bind("127.0.0.1", port).sync().channel();
        this.port = ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private final class Handler extends SimpleChannelInboundHandler<FullHttpRequest> {
        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
            boolean keepAlive = HttpUtil.isKeepAlive(req);
            String path = new QueryStringDecoder(req.uri()).path();

            if ("/stats".equals(path)) {
                if (!HttpMethod.GET.equals(req.method())) {
                    HttpResponseWriter.sendResponse(
                            ctx, keepAlive, HttpResponseStatus.METHOD_NOT_ALLOWED,
                            TEXT_CONTENT_TYPE, "Method not allowed\n".getBytes(CharsetUtil.UTF_8),
                            java.util.Map.of(HttpHeaderNames.ALLOW.toString(), "GET"));
                    return;
                }
                sendJson(ctx, keepAlive, HttpResponseStatus.OK, scheduler.stats());
                return;
            }

            if (!"/generate".equals(path)) {
                sendText(ctx, keepAlive, HttpResponseStatus.NOT_FOUND, "Not found\n");
                return;
            }

            if (!HttpMethod.POST.equals(req.method())) {
                HttpResponseWriter.sendResponse(
                        ctx, keepAlive, HttpResponseStatus.METHOD_NOT_ALLOWED,
                        TEXT_CONTENT_TYPE, "Method not allowed\n".getBytes(CharsetUtil.UTF_8),
                        java.util.Map.of(HttpHeaderNames.ALLOW.toString(), "POST"));
                return;
            }

            InferenceRequest inferenceRequest;
            try {
                String body = req.content().toString(CharsetUtil.UTF_8);
                inferenceRequest = mapper.readValue(body, InferenceRequest.class);
                if (inferenceRequest == null) {
                    throw new IllegalArgumentException("Request body must be a JSON object");
                }
            } catch (Exception e) {
                sendText(ctx, keepAlive, HttpResponseStatus.BAD_REQUEST,
                        "Invalid request: " + e.getMessage() + "\n");
                return;
            }

            scheduler.submit(inferenceRequest).whenComplete((result, error) ->
                    ctx.executor().execute(() -> {
                        if (!ctx.channel().isActive()) {
                            return;
                        }
                        if (error != null) {
                            Throwable cause = error instanceof CompletionException && error.getCause() != null
                                    ? error.getCause()
                                    : error;
                            HttpResponseStatus status = cause instanceof IllegalArgumentException
                                    ? HttpResponseStatus.TOO_MANY_REQUESTS
                                    : HttpResponseStatus.SERVICE_UNAVAILABLE;
                            sendText(ctx, keepAlive, status, cause.getMessage() + "\n");
                            return;
                        }
                        sendJson(ctx, keepAlive, HttpResponseStatus.OK, result);
                    }));
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    private void sendJson(
            ChannelHandlerContext ctx,
            boolean keepAlive,
            HttpResponseStatus status,
            Object payload) {
        try {
            byte[] bytes = mapper.writeValueAsBytes(payload);
            HttpResponseWriter.sendResponse(ctx, keepAlive, status, JSON_CONTENT_TYPE, bytes);
        } catch (JsonProcessingException e) {
            sendText(ctx, keepAlive, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    "Serialization failed\n");
        }
    }

    private static void sendText(
            ChannelHandlerContext ctx,
            boolean keepAlive,
            HttpResponseStatus status,
            String message) {
        HttpResponseWriter.sendResponse(
                ctx, keepAlive, status, TEXT_CONTENT_TYPE, message.getBytes(CharsetUtil.UTF_8));
    }

    @Override
    public void close() {
        serverChannel.close().syncUninterruptibly();
        workerGroup.shutdownGracefully().syncUninterruptibly();
        bossGroup.shutdownGracefully().syncUninterruptibly();
        scheduler.close();
    }
}
