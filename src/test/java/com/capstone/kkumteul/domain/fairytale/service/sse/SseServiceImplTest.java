package com.capstone.kkumteul.domain.fairytale.service.sse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * SSE 연결 관리 단위 테스트.
 * 모든 연결에 :heartbeat 주석을 보내고, 전송(하트비트 · 이벤트)이 실패한 연결만 맵에서 정리한다.
 */
class SseServiceImplTest {

    private SseServiceImpl service;
    private Map<Long, SseEmitter> emitters;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        service = new SseServiceImpl();
        emitters = (Map<Long, SseEmitter>) ReflectionTestUtils.getField(service, "sseEmittersMap");
    }

    @Test
    @DisplayName("각 연결에 :heartbeat 주석을 보내고, 전송이 실패한 연결만 제거")
    void sendsHeartbeatAndRemovesOnlyFailedEmitters() throws IOException {
        SseEmitter healthy1 = mock(SseEmitter.class);
        SseEmitter brokenPipe = mock(SseEmitter.class);
        SseEmitter completed = mock(SseEmitter.class);
        SseEmitter healthy2 = mock(SseEmitter.class);
        doThrow(new IOException("Broken pipe")).when(brokenPipe).send(any(SseEmitter.SseEventBuilder.class));
        doThrow(new IllegalStateException("ResponseBodyEmitter has already completed"))
                .when(completed).send(any(SseEmitter.SseEventBuilder.class));
        emitters.put(1L, healthy1);
        emitters.put(2L, brokenPipe);
        emitters.put(3L, completed);
        emitters.put(4L, healthy2);

        service.sendHeartbeat();

        ArgumentCaptor<SseEmitter.SseEventBuilder> captor = ArgumentCaptor.forClass(SseEmitter.SseEventBuilder.class);
        verify(healthy1, times(1)).send(captor.capture());
        verify(brokenPipe, times(1)).send(any(SseEmitter.SseEventBuilder.class));
        verify(completed, times(1)).send(any(SseEmitter.SseEventBuilder.class));
        verify(healthy2, times(1)).send(any(SseEmitter.SseEventBuilder.class));

        assertThat(payloadOf(captor.getValue())).startsWith(":heartbeat\n");
        assertThat(emitters).containsOnlyKeys(1L, 4L);
        assertThat(emitters.get(1L)).isSameAs(healthy1);
        assertThat(emitters.get(4L)).isSameAs(healthy2);
    }

    @Test
    @DisplayName("하트비트가 실패한 사이 같은 동화로 재연결됐으면 새 연결은 지우지 않음")
    void keepsReconnectedEmitterWhenOldHeartbeatFails() throws IOException {
        SseEmitter stale = mock(SseEmitter.class);
        SseEmitter reconnected = mock(SseEmitter.class);
        doAnswer(invocation -> {
            emitters.put(1L, reconnected);
            throw new IOException("Broken pipe");
        }).when(stale).send(any(SseEmitter.SseEventBuilder.class));
        emitters.put(1L, stale);

        service.sendHeartbeat();

        assertThat(emitters).containsEntry(1L, reconnected);
    }

    @Test
    @DisplayName("이벤트 전송이 실패하면(IOException · 이미 완료된 연결) 그 연결만 제거")
    void sendToClientRemovesOnlyFailedEmitter() throws IOException {
        SseEmitter brokenPipe = mock(SseEmitter.class);
        SseEmitter completed = mock(SseEmitter.class);
        SseEmitter healthy = mock(SseEmitter.class);
        doThrow(new IOException("Broken pipe")).when(brokenPipe).send(any(SseEmitter.SseEventBuilder.class));
        doThrow(new IllegalStateException("ResponseBodyEmitter has already completed"))
                .when(completed).send(any(SseEmitter.SseEventBuilder.class));
        emitters.put(1L, brokenPipe);
        emitters.put(2L, completed);
        emitters.put(3L, healthy);

        service.sendToClient(1L, "page_content", "payload");
        service.sendToClient(2L, "page_content", "payload");
        service.sendToClient(3L, "page_content", "payload");

        assertThat(emitters).containsOnlyKeys(3L);
        verify(healthy, times(1)).send(any(SseEmitter.SseEventBuilder.class));
        verify(healthy, never()).complete();
    }

    @Test
    @DisplayName("done 이벤트를 보내면 스트림을 완료한다")
    void sendToClientCompletesOnDone() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        emitters.put(1L, emitter);

        service.sendToClient(1L, "done", "1");

        ArgumentCaptor<SseEmitter.SseEventBuilder> captor = ArgumentCaptor.forClass(SseEmitter.SseEventBuilder.class);
        verify(emitter).send(captor.capture());
        verify(emitter).complete();
        assertThat(payloadOf(captor.getValue())).contains("event:done\n").contains("data:1\n");
    }

    private static String payloadOf(SseEmitter.SseEventBuilder builder) {
        return builder.build().stream()
                .map(ResponseBodyEmitter.DataWithMediaType::getData)
                .map(String::valueOf)
                .collect(Collectors.joining());
    }
}
