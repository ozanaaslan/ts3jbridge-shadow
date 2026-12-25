package com.github.ozanaaslan.ts3jbridge.shadow.server;

import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.PongMessage;
import jakarta.websocket.Session;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** One client over a web socket. Writes on a thread of its own, so a slow client never holds up the others. */
final class Connection extends Endpoint implements Hub.Wire {

    static final String HOST = "shadow.host";
    private static final int LONGEST = 32 * 1024;
    private static final int WAITING = 600;
    private static final Object END = new Object();

    static final String IP = "shadow.ip";
    private static final Object PING = new Object();
    private final Hub hub;
    private final LinkedBlockingQueue<Object> out = new LinkedBlockingQueue<>();
    private volatile Session session;
    private volatile Hub.Guest guest;

    Connection(Hub hub) {
        this.hub = hub;
    }

    @Override
    public void onOpen(Session s, EndpointConfig config) {
        session = s;
        s.addMessageHandler(PongMessage.class, (MessageHandler.Whole<PongMessage>) p -> {
            if (p.getApplicationData().remaining() == 8) {
                hub.ping(guest, (System.nanoTime() - p.getApplicationData().getLong()) / 1_000_000);
            }
        });
        s.setMaxTextMessageBufferSize(LONGEST);
        s.setMaxBinaryMessageBufferSize(2048);
        s.setMaxIdleTimeout(45_000); // clients say something every 10 seconds
        guest = hub.arrived(this, String.valueOf(config.getUserProperties().getOrDefault(HOST, "")), String.valueOf(config.getUserProperties().getOrDefault(IP, "")));
        s.addMessageHandler(String.class, (MessageHandler.Whole<String>) text -> hub.text(guest, text));
        s.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) b -> {
            byte[] packet = new byte[b.remaining()];
            b.get(packet);
            hub.sound(guest, packet);
        });
        Thread.ofVirtual().name("shadow-write").start(this::write);
    }

    private void write() {
        try {
            while (true) {
                Object next = out.poll(60, TimeUnit.SECONDS);
                if (next == END || next == null && !session.isOpen()) {
                    session.close(new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, ""));
                    return;
                }
                if (next == PING) {
                    session.getBasicRemote().sendPing(ByteBuffer.allocate(8).putLong(System.nanoTime()).flip());
                } else if (next instanceof String text) {
                    session.getBasicRemote().sendText(text);
                } else if (next instanceof byte[] sound) {
                    session.getBasicRemote().sendBinary(ByteBuffer.wrap(sound));
                }
            }
        } catch (IOException | InterruptedException | IllegalStateException e) {
            gone();
            try {
                session.close();
            } catch (IOException x) {
                // it is
            }
        }
    }

    private void gone() {
        Hub.Guest g = guest;
        if (g != null) {
            hub.left(g);
        }
    }

    @Override
    public void onClose(Session s, CloseReason reason) {
        out.add(END);
        gone();
    }

    @Override
    public void onError(Session s, Throwable t) {
        gone();
    }

    @Override
    public void text(String message) {
        if (out.size() > WAITING) {
            close();
        } else {
            out.add(message);
        }
    }

    @Override
    public void sound(byte[] packet) {
        if (out.size() < 25) { // old sound is worth nothing
            out.add(packet);
        }
    }

    @Override
    public void ping() {
        out.add(PING);
    }

    @Override
    public void close() {
        out.add(END);
    }
}
