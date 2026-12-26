package org.agent;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.agent.handler.ChatHandler;
import org.agent.router.Route;
import org.agent.router.RouterHandler;
import org.agent.services.OpenAiService;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;

public final class Main {
    public static void main(String[] args) throws InterruptedException {
        ObjectMapper mapper = new ObjectMapper();
        OpenAiService openAiService = new OpenAiService(mapper);

        Route routes = new Route();
        ChatHandler chatHandler = new ChatHandler(mapper, openAiService);
        routes.addRoute(HttpMethod.POST, "/api/chat", chatHandler);
                
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8081"));
        NioEventLoopGroup bossGroup = new NioEventLoopGroup(1);
        NioEventLoopGroup workerGroup = new NioEventLoopGroup();

        try {
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline()
                                    .addLast(new HttpServerCodec())
                                    .addLast(new HttpObjectAggregator(65_536))
                                    .addLast(new RouterHandler(routes));
                        }
                    });

            Channel server = bootstrap.bind(port).sync().channel();
            System.out.println("Listening on http://localhost:" + port);
            server.closeFuture().sync();
        } finally {
            workerGroup.shutdownGracefully().sync();
            bossGroup.shutdownGracefully().sync();
        }
    }
}