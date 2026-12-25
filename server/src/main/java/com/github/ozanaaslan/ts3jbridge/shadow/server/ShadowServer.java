package com.github.ozanaaslan.ts3jbridge.shadow.server;

import jakarta.servlet.ServletContext;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import jakarta.websocket.HandshakeResponse;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.tomcat.websocket.server.WsSci;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/** A voice server for the TeamSpeak module Shadow. People connect with shadow://address in TeamSpeak's own dialog. */
@SpringBootApplication
@EnableConfigurationProperties(ServerSettings.class)
@EnableJpaRepositories(considerNestedRepositories = true)
public class ShadowServer {

    private static final ThreadLocal<String> CALLER = new ThreadLocal<>(); // the IP address, for the handshake of a web socket

    public static void main(String[] args) {
        start(args);
    }

    static org.springframework.context.ConfigurableApplicationContext start(String... args) {
        SpringApplication app = new SpringApplication(ShadowServer.class);
        app.addListeners((ApplicationListener<ApplicationEnvironmentPreparedEvent>) e -> {
            var env = e.getEnvironment();
            Path data = Path.of(env.getProperty("shadow.data", "data")).toAbsolutePath().normalize();
            env.getPropertySources().addFirst(new MapPropertySource("shadow-data", Map.of("shadow.data", data.toString()))); // the database wants all of it
            try {
                Storage.folder(data);
            } catch (IOException x) {
                throw new IllegalStateException("The folder for the data could not be made: " + x.getMessage(), x);
            }
            if (env.getProperty("shadow.tls", "self").equals("self")) {
                try {
                    env.getPropertySources().addFirst(new MapPropertySource("shadow-tls", Certificate.properties(data)));
                } catch (IOException x) {
                    throw new IllegalStateException("The certificate could not be made: " + x.getMessage(), x);
                }
            }
        });
        return app.run(args);
    }

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> webSockets() {
        return factory -> {
            factory.addContextValves(new ValveBase(true) { // after the one that knows about proxies
                @Override
                public void invoke(Request request, Response response) throws IOException, jakarta.servlet.ServletException {
                    if (Tunnel.through(request.getPeerAddr(), request.getRemotePort())) {
                        request.setRemoteAddr(Tunnel.FROM); // whatever its headers say
                    }
                    CALLER.set(request.getRemoteAddr());
                    try {
                        getNext().invoke(request, response);
                    } finally {
                        CALLER.remove();
                    }
                }
            });
            factory.addContextCustomizers(c -> {
            c.addServletContainerInitializer(new WsSci(), null);
            c.addApplicationListener("org.apache.tomcat.websocket.server.WsContextListener");
            });
        };
    }

    @Bean
    Hub hub(Storage storage, ServerSettings settings, Shelf shelf, Journal journal, Posts posts, Sounds sounds) {
        return new Hub(storage, settings, shelf, journal, posts, sounds);
    }

    @Bean
    ApplicationListener<org.springframework.boot.web.server.context.WebServerInitializedEvent> sound(Hub hub, ServerSettings settings, @org.springframework.beans.factory.annotation.Value("${server.address:}") String own) {
        return e -> hub.started(e.getWebServer().getPort(), settings.udp(), own);
    }

    @Bean
    ApplicationListener<org.springframework.context.event.ContextClosedEvent> goodbye(Hub hub) {
        return e -> hub.stop();
    }

    @Bean
    ServletContextInitializer connections(Hub hub) {
        return context -> context.addListener(new jakarta.servlet.ServletContextListener() {
            @Override
            public void contextInitialized(jakarta.servlet.ServletContextEvent e) {
                open(e.getServletContext(), hub);
            }
        });
    }

    private static void open(ServletContext context, Hub hub) {
        add(context, "/shadow", Connection.class, () -> new Connection(hub));
        add(context, Lines.PATH, Lines.Line.class, () -> hub.lines().line());
    }

    private static void add(ServletContext context, String path, Class<? extends jakarta.websocket.Endpoint> kind, java.util.function.Supplier<jakarta.websocket.Endpoint> made) {
        ServerContainer container = (ServerContainer) context.getAttribute(ServerContainer.class.getName());
        ServerEndpointConfig config = ServerEndpointConfig.Builder.create(kind, path).configurator(new ServerEndpointConfig.Configurator() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T getEndpointInstance(Class<T> type) {
                return (T) made.get();
            }

            @Override
            public void modifyHandshake(ServerEndpointConfig c, HandshakeRequest request, HandshakeResponse response) {
                List<String> host = request.getHeaders().getOrDefault("host", List.of());
                c.getUserProperties().put(Connection.IP, CALLER.get() == null ? "" : CALLER.get());
                c.getUserProperties().put(Connection.HOST, host.isEmpty() ? "" : host.get(0));
            }

            @Override
            public boolean checkOrigin(String origin) {
                return origin == null || origin.isEmpty(); // no web pages
            }
        }).build();
        try {
            container.addEndpoint(config);
        } catch (DeploymentException e) {
            throw new IllegalStateException(e);
        }
    }
}
