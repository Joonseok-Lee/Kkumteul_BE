package com.capstone.kkumteul.domain.fairytale.service;

import com.capstone.kkumteul.domain.fairytale.entity.Paragraph;
import com.capstone.kkumteul.domain.fairytale.repository.ParagraphRepository;
import com.capstone.kkumteul.domain.fairytale.service.sse.SseService;
import com.capstone.kkumteul.domain.fairytale.web.dto.SseEventRes;
import com.capstone.kkumteul.domain.vocab.entity.WordEntry;
import com.capstone.kkumteul.domain.vocab.repository.WordEntryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 삽화 즉시 전송 단위 테스트.
 * 삽화가 먼저 도착하면 부분 page_content 를 1회 보내되 완료 집계 · Redis 키는 건드리지 않고,
 * 세 작업이 모두 끝나면 전체 page_content 를 쪽마다 정확히 1회 보낸다. (같은 쪽 최대 2회)
 */
@ExtendWith(MockitoExtension.class)
class FairytaleCheckServiceImageReadyTest {

    @Mock private RedisTemplate<String, String> redisTemplate;
    @Mock private ValueOperations<String, String> valueOps;
    @Mock private SseService sseService;
    @Mock private WordEntryRepository wordEntryRepository;
    @Mock private ParagraphRepository paragraphRepository;

    @InjectMocks private FairytaleCheckServiceImpl service;

    private static final Long FAIRYTALE_ID = 10L;
    private static final int PAGE = 3;
    private static final String IMAGE_URL = "https://cdn.example.com/10/3.png";
    private static final String TTS_URL = "https://cdn.example.com/10/3.mp3";
    private static final String PAGE_SENT = "page_sent:10:3";

    /** Redis 문자열 값 대역. 서비스가 쓴 마커를 이어지는 완료 판단에서 그대로 읽는다. */
    private final Map<String, String> redis = new HashMap<>();

    @BeforeEach
    void setUp() {
        // 단어 fallback 이 끼어들지 않도록 임계를 넉넉히 두고, 문단은 방금 만든 것으로 둔다.
        ReflectionTestUtils.setField(service, "vocabFallbackThresholdSeconds", 300L);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(inv -> redis.get(inv.<String>getArgument(0)));
        doAnswer(inv -> redis.put(inv.getArgument(0), inv.getArgument(1)))
                .when(valueOps).set(anyString(), anyString());
        // 아래는 전체 전송 경로에서만 쓰인다.
        lenient().when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(inv -> redis.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null);
        lenient().when(valueOps.increment(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            long next = Long.parseLong(redis.getOrDefault(key, "0")) + 1;
            redis.put(key, String.valueOf(next));
            return next;
        });
        lenient().when(redisTemplate.delete(anyString()))
                .thenAnswer(inv -> redis.remove(inv.<String>getArgument(0)) != null);
    }

    @Test
    @DisplayName("삽화가 먼저 도착하면 본문 · 삽화로 page_content 1회 전송, 완료 집계 · 키 삭제 없음")
    void sendsImageReadyWhenVocabAndTtsPending() {
        when(paragraphRepository.findByFairytaleIdAndPage(FAIRYTALE_ID, PAGE))
                .thenReturn(List.of(paragraph("첫 문장\n둘째 문장", IMAGE_URL)));

        service.markImageDone(FAIRYTALE_ID, PAGE);

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(sseService, times(1)).sendToClient(any(), any(), any());
        verify(sseService).sendToClient(eq(FAIRYTALE_ID), eq("page_content"), captor.capture());

        SseEventRes event = (SseEventRes) captor.getValue();
        assertThat(event.fairytaleId()).isEqualTo(FAIRYTALE_ID);
        assertThat(event.pageNo()).isEqualTo(PAGE);
        assertThat(event.text()).containsExactly("첫 문장", "둘째 문장");
        assertThat(event.imageUrl()).isEqualTo(IMAGE_URL);
        assertThat(event.vocab()).isNull();
        assertThat(event.ttsUrl()).isNull();

        verify(redisTemplate, never()).delete(anyString());
        verify(valueOps, never()).increment(anyString());
        assertThat(redis).doesNotContainKey(PAGE_SENT);
    }

    @Test
    @DisplayName("세 작업이 모두 끝난 상태면 전체 page_content 1회 전송 + 키 3개 삭제 + 완료 집계, 부분 전송 없음")
    void sendsFullContentOnceWhenAllDone() {
        redis.put("vocab:10:3", "done");
        redis.put("tts:10:3", "done@" + TTS_URL);
        when(paragraphRepository.findByFairytaleIdAndPage(FAIRYTALE_ID, PAGE))
                .thenReturn(List.of(paragraph("한 문장", IMAGE_URL)));
        when(wordEntryRepository.findByFairytaleIdAndPageNo(FAIRYTALE_ID, PAGE))
                .thenReturn(Optional.of(WordEntry.builder().pageNo(PAGE).word("반짝").meaning("빛이 잠깐 나는 모양").build()));

        service.markImageDone(FAIRYTALE_ID, PAGE);

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(sseService, times(1)).sendToClient(any(), any(), any());
        verify(sseService).sendToClient(eq(FAIRYTALE_ID), eq("page_content"), captor.capture());

        SseEventRes event = (SseEventRes) captor.getValue();
        assertThat(event.text()).containsExactly("한 문장");
        assertThat(event.imageUrl()).isEqualTo(IMAGE_URL);
        assertThat(event.ttsUrl()).isEqualTo(TTS_URL);
        assertThat(event.vocab()).isEqualTo(new SseEventRes.Vocabulary("반짝", "빛이 잠깐 나는 모양"));

        verify(redisTemplate).delete("vocab:10:3");
        verify(redisTemplate).delete("image:10:3");
        verify(redisTemplate).delete("tts:10:3");
        verify(valueOps, times(1)).increment("sent:10");
        // 전체 전송에서만 문단을 읽는다. 부분 전송 경로를 탔다면 두 번 읽는다.
        verify(paragraphRepository, times(1)).findByFairytaleIdAndPage(FAIRYTALE_ID, PAGE);
    }

    @Test
    @DisplayName("삽화 → 단어 → 음성 순서로 오면 page_content 2회(부분 · 전체), 완료 집계 1회, 그 뒤에 done")
    void imageThenVocabThenTtsSendsTwiceThenDone() {
        redis.put("total:10", "1");
        when(paragraphRepository.findByFairytaleIdAndPage(FAIRYTALE_ID, PAGE))
                .thenReturn(List.of(paragraph("한 문장", IMAGE_URL)));

        service.markImageDone(FAIRYTALE_ID, PAGE);
        service.markVocabDone(FAIRYTALE_ID, PAGE);
        service.markTtsFileDone(FAIRYTALE_ID, PAGE, TTS_URL);

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        InOrder order = inOrder(sseService);
        order.verify(sseService, times(2)).sendToClient(eq(FAIRYTALE_ID), eq("page_content"), captor.capture());
        order.verify(sseService).sendToClient(FAIRYTALE_ID, "done", "10");
        verify(sseService, times(3)).sendToClient(any(), any(), any());

        List<Object> events = captor.getAllValues();
        assertThat(((SseEventRes) events.get(0)).ttsUrl()).isNull();
        assertThat(((SseEventRes) events.get(1)).ttsUrl()).isEqualTo(TTS_URL);
        assertThat(events).allSatisfy(e -> assertThat(((SseEventRes) e).imageUrl()).isEqualTo(IMAGE_URL));
        verify(valueOps, times(1)).increment("sent:10");
    }

    @Test
    @DisplayName("전체 전송 뒤 같은 쪽 삽화 메시지가 다시 와도(Kafka 재전달) page_content 를 더 보내지 않음")
    void redeliveredImageAfterFullSendIsIgnored() {
        redis.put("vocab:10:3", "done");
        redis.put("tts:10:3", "done@" + TTS_URL);
        when(paragraphRepository.findByFairytaleIdAndPage(FAIRYTALE_ID, PAGE))
                .thenReturn(List.of(paragraph("한 문장", IMAGE_URL)));

        service.markImageDone(FAIRYTALE_ID, PAGE);
        service.markImageDone(FAIRYTALE_ID, PAGE);

        verify(sseService, times(1)).sendToClient(eq(FAIRYTALE_ID), eq("page_content"), any());
        verify(valueOps, times(1)).increment("sent:10");
    }

    @Test
    @DisplayName("다른 리스너가 이미 전체 전송을 선점한 쪽은 다시 보내지도, 집계하지도, 부분 전송하지도 않음")
    void skipsWhenAnotherListenerAlreadyClaimedPage() {
        redis.put("vocab:10:3", "done");
        redis.put("tts:10:3", "done@" + TTS_URL);
        redis.put(PAGE_SENT, "done");

        service.markImageDone(FAIRYTALE_ID, PAGE);

        verify(sseService, never()).sendToClient(any(), any(), any());
        verify(redisTemplate, never()).delete(anyString());
        verify(valueOps, never()).increment(anyString());
        verify(paragraphRepository, never()).findByFairytaleIdAndPage(FAIRYTALE_ID, PAGE);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "  ")
    @DisplayName("문단의 imageUrl 이 비어 있으면 부분 전송하지 않음")
    void skipsImageReadyWhenImageUrlBlank(String imageUrl) {
        when(paragraphRepository.findByFairytaleIdAndPage(FAIRYTALE_ID, PAGE))
                .thenReturn(List.of(paragraph("한 문장", imageUrl)));

        service.markImageDone(FAIRYTALE_ID, PAGE);

        verify(sseService, never()).sendToClient(any(), any(), any());
        verify(redisTemplate, never()).delete(anyString());
        verify(valueOps, never()).increment(anyString());
    }

    private Paragraph paragraph(String text, String imageUrl) {
        Paragraph p = Paragraph.builder().page(PAGE).text(text).imageUrl(imageUrl).build();
        ReflectionTestUtils.setField(p, "createdAt", LocalDateTime.now());
        return p;
    }
}
