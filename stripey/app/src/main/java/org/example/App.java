package org.example;

import java.io.IOException;

import org.example.handlers.DispatcherHandler;
import org.example.handlers.PaymentHandler;
import org.example.repository.RedisRepository;
import org.example.router.Router;
import org.example.services.PaymentService;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;

public class App {

    private static final int port = 8082;

    public static void main(String[] args) throws IOException {
        EventLoopGroup bossGroup = new NioEventLoopGroup(1); //for now 1thread acccepts
        EventLoopGroup workerGroup = new NioEventLoopGroup(); //2xCpu cores default

        Router router = new Router();

        router.addRoute(HttpMethod.GET, "/health", (ctx, req) -> {
            String json = "{\"status\": \"UP\"}";
            FullHttpResponse res = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1,
                    HttpResponseStatus.OK,
                    Unpooled.copiedBuffer(json, java.nio.charset.StandardCharsets.UTF_8)
            );
            res.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
            res.headers().set(HttpHeaderNames.CONTENT_LENGTH, res.content().readableBytes());
            ctx.writeAndFlush(res);
        });

        // 2. Initialize Payment Pipeline
        RedisRepository redisRepo = new RedisRepository();
        PaymentService paymentService = new PaymentService(redisRepo);
        PaymentHandler paymentHandler = new PaymentHandler(paymentService);

        StripeWebhookHandler stripeWebhookHandler = new StripeWebhookHandler();

        // 3. Register payment route
        router.addRoute(HttpMethod.POST, "/api/payments", paymentHandler);
        router.addRoute(HttpMethod.POST, "/api/webhooks/stripe", webhookHandler);

        try {
            ServerBootstrap b = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        protected void initChannel(SocketChannel ch) {
                            ChannelPipeline p = ch.pipeline();
                            p.addLast(new HttpServerCodec()); // bytes -> httpRequest
                            p.addLast(new HttpObjectAggregator(65536)); // chunks httpRequest to FullHttpRequest
                            p.addLast(new DispatcherHandler(router));
                        }
                    });

            ChannelFuture f = b.bind(port).sync();
            System.out.println("Server started on port " + port);
            f.channel().closeFuture().sync(); //server alive, (like a while loop)

        } catch (Exception e) {
            System.out.print(e);
        } finally {
            workerGroup.shutdownGracefully();
            bossGroup.shutdownGracefully();
        }
    }
}
