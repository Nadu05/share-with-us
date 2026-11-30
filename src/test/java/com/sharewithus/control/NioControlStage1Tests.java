package com.sharewithus.control;

import com.sharewithus.common.MessageType;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class NioControlStage1Tests {

    @Test
    void frameCodecHandlesPartialAndCoalescedReads() {
        ByteBuffer first = FrameCodec.encode(MessageType.CHAT_MSG, "hello".getBytes(StandardCharsets.UTF_8));
        ByteBuffer second = FrameCodec.encode(MessageType.PEER_LOOKUP, "bob".getBytes(StandardCharsets.UTF_8));

        ByteBuffer combined = ByteBuffer.allocate(first.remaining() + second.remaining());
        combined.put(first);
        combined.put(second);
        combined.flip();

        // Feed only the first 5 bytes (partial frame)
        ByteBuffer readBuf = ByteBuffer.allocate(256);
        for (int i = 0; i < 5; i++) {
            readBuf.put(combined.get());
        }
        assertThat(FrameCodec.decodeAll(readBuf)).isEmpty();

        // Feed the rest (completes frame 1 + full frame 2 coalesced)
        readBuf.put(combined);
        List<Frame> decoded = FrameCodec.decodeAll(readBuf);
        assertThat(decoded).hasSize(2);
        assertThat(decoded.get(0).type()).isEqualTo(MessageType.CHAT_MSG);
        assertThat(decoded.get(0).payloadAsUtf8()).isEqualTo("hello");
        assertThat(decoded.get(1).type()).isEqualTo(MessageType.PEER_LOOKUP);
        assertThat(decoded.get(1).payloadAsUtf8()).isEqualTo("bob");
    }

    @Test
    void serverAndClientExchangeFramedMessagesOverTcp() throws Exception {
        NioControlServer server = new NioControlServer(0);
        CountDownLatch serverReceived = new CountDownLatch(1);
        CountDownLatch clientReceived = new CountDownLatch(1);
        AtomicReference<String> serverReply = new AtomicReference<>();
        AtomicReference<String> handlerThreadName = new AtomicReference<>();

        server.registerHandler(MessageType.CHAT_MSG, (session, frame) -> {
            handlerThreadName.set(Thread.currentThread().getName());
            session.setUserId("u-1");
            session.setRoomId("room-1");
            serverReceived.countDown();
            server.sendToSession(session, MessageType.CHAT_MSG,
                    ("echo:" + frame.payloadAsUtf8()).getBytes(StandardCharsets.UTF_8));
        });

        server.start();
        try (NioControlClient client = new NioControlClient()) {
            client.registerHandler(MessageType.CHAT_MSG, (session, frame) -> {
                serverReply.set(frame.payloadAsUtf8());
                clientReceived.countDown();
            });

            client.connect("127.0.0.1", server.getBoundPort());
            client.send(MessageType.CHAT_MSG, "ping-nio".getBytes(StandardCharsets.UTF_8));

            assertThat(serverReceived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(clientReceived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(serverReply.get()).isEqualTo("echo:ping-nio");
            assertThat(handlerThreadName.get()).startsWith("nio-control-worker");
        } finally {
            server.stop();
        }
    }
}
