package com.capstone.kkumteul.domain.fairytale.service.sse;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
public class SseServiceImpl implements SseService {

    private static final long TIMEOUT_MS = 1000L * 60 * 60;

    /**
     * 하트비트 주기. nginx proxy_read_timeout(기본 60초)과 앱의 무응답 판단(90초)보다 짧아야 한다.
     * 삽화 1장이 1분을 넘기는 동안 연결이 끊기면 그 사이에 보낸 쪽이 유실된다.
     */
    static final long HEARTBEAT_INTERVAL_MS = 20_000L;

    private final Map<Long, SseEmitter> sseEmittersMap = new ConcurrentHashMap<>();

    public SseEmitter subscribe(Long fairytaleId) {
        SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        sseEmittersMap.put(fairytaleId, emitter);

        // 재연결 뒤에 끊긴 이전 연결의 콜백이 늦게 와도 새 연결을 지우지 않도록, 자기 자신일 때만 지운다.
        emitter.onCompletion(() -> sseEmittersMap.remove(fairytaleId, emitter));
        emitter.onTimeout(() -> sseEmittersMap.remove(fairytaleId, emitter));
        emitter.onError(e -> {
            log.warn("SSE 에러 fairytaleId={}", fairytaleId, e);
            sseEmittersMap.remove(fairytaleId, emitter);
        });

        //연결 성공시
        sendToClient(fairytaleId, "connect", "sse connect...");

        return emitter;
    }

    public void sendToClient(Long fairytaleId, String eventName, Object data) {
        SseEmitter emitter = sseEmittersMap.get(fairytaleId);
        if (emitter == null) return;
        try {
            emitter.send(SseEmitter.event()
                    .name(eventName)
                    .data(data));
            if ("done".equals(eventName)) {
                emitter.complete(); //sse 스트림 종료
            }
        } catch (IOException | IllegalStateException e) {
            // 앱이 연결을 끊었거나(Broken pipe) 이미 완료된 연결이다. 정상 흐름에서도 생기므로 스택은 남기지 않는다.
            log.warn("SSE 전송 실패, 연결 정리 fairytaleId={}, event={}, cause={}", fairytaleId, eventName, e.toString());
            sseEmittersMap.remove(fairytaleId, emitter);
        }
    }

    /**
     * 생성 중에는 쪽 사이 간격이 수 분까지 벌어진다. 주석 이벤트(:heartbeat)로 연결을 살려 둔다.
     * 앱은 주석 줄을 이벤트로 처리하지 않고 무응답 타이머만 다시 맞춘다.
     */
    @Scheduled(fixedRate = HEARTBEAT_INTERVAL_MS)
    public void sendHeartbeat() {
        sseEmittersMap.forEach((fairytaleId, emitter) -> {
            try {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            } catch (IOException | IllegalStateException e) {
                log.debug("SSE 하트비트 실패, 연결 정리 fairytaleId={}", fairytaleId);
                sseEmittersMap.remove(fairytaleId, emitter);
            }
        });
    }
}
