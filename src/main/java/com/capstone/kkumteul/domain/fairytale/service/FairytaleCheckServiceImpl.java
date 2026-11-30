package com.capstone.kkumteul.domain.fairytale.service;

import com.capstone.kkumteul.domain.fairytale.entity.Paragraph;
import com.capstone.kkumteul.domain.fairytale.repository.ParagraphRepository;
import com.capstone.kkumteul.domain.fairytale.service.sse.SseService;
import com.capstone.kkumteul.domain.fairytale.web.dto.SseEventRes;
import com.capstone.kkumteul.domain.vocab.repository.WordEntryRepository;
import com.capstone.kkumteul.domain.voice.repository.TtsHistoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class FairytaleCheckServiceImpl implements FairytaleCheckService {

    private final RedisTemplate<String, String> redisTemplate;
    private final SseService sseService;
    private final WordEntryRepository wordEntryRepository;
    private final ParagraphRepository paragraphRepository;
    private final TtsHistoryRepository ttsHistoryRepository;

    @Value("${vocab.fallback-threshold-seconds:300}")
    private long vocabFallbackThresholdSeconds;

    private static final String VOCAB_KEY = "vocab:%d:%d";
    private static final String IMAGE_KEY = "image:%d:%d";
    private static final String TTS_KEY = "tts:%d:%d";
    private static final String TOTAL_KEY = "total:%d";
    private static final String SENT_KEY = "sent:%d";
    private static final String DONE = "done";

    @Override
    public void markVocabDone(Long fairytaleId, int page) {
        redisTemplate.opsForValue().set(String.format(VOCAB_KEY, fairytaleId, page), DONE);
        log.info("[VOCAB DONE] fairytaleId={}, page={}", fairytaleId, page);
        checkAndSend(fairytaleId, page);
    }

    /**
     * 삽화는 쪽 생성에서 가장 오래 걸려서, 단어 · 음성을 기다리지 않고 도착 즉시 본문과 함께 보낸다.
     * 세 작업이 모두 끝나면 checkAndSend 가 같은 쪽을 한 번 더 보낸다. (앱은 쪽 번호로 합친다)
     */
    @Override
    public void markImageDone(Long fairytaleId, int page) {
        redisTemplate.opsForValue().set(String.format(IMAGE_KEY, fairytaleId, page), DONE);
        log.info("[IMAGE DONE] fairytaleId={}, page={}", fairytaleId, page);
        forceVocabIfStale(fairytaleId, page);
        if (!checkAndSend(fairytaleId, page)) {
            sendImageReady(fairytaleId, page);
        }
    }

    @Override
    public void markTtsFileDone(Long fairytaleId, int page, String ttsUrl) {
        redisTemplate.opsForValue().set(String.format(TTS_KEY, fairytaleId, page), DONE.concat("@" + ttsUrl));
        log.info("[TTS DONE] fairytaleId={}, page={}", fairytaleId, page);
        checkAndSend(fairytaleId, page);
    }

    /**
     * image done 시점에 vocab 마커가 없고 paragraph 생성 후 임계 초과면 빈 vocab으로 강제 mark.
     * AI Producer가 vocab_extracted를 누락한 경우의 SSE hang을 방지한다.
     */
    private void forceVocabIfStale(Long fairytaleId, int page) {
        String vocabKey = String.format(VOCAB_KEY, fairytaleId, page);
        if (redisTemplate.opsForValue().get(vocabKey) != null) return;

        List<Paragraph> paragraphs = paragraphRepository.findByFairytaleIdAndPage(fairytaleId, page);
        if (paragraphs.isEmpty()) return;

        LocalDateTime created = paragraphs.getFirst().getCreatedAt();
        if (created == null) return;
        long ageSeconds = Duration.between(created, LocalDateTime.now()).getSeconds();
        if (ageSeconds < vocabFallbackThresholdSeconds) return;

        log.warn("vocab fallback fired fairytaleId={}, page={}, ageSeconds={}", fairytaleId, page, ageSeconds);
        redisTemplate.opsForValue().set(vocabKey, DONE);
    }

    // FIXME isBothDone -> isAllDone
    @Override
    public boolean isBothDone(Long fairytaleId, int page) {
        String vocabStatus = redisTemplate.opsForValue().get(String.format(VOCAB_KEY, fairytaleId, page));
        String imageStatus = redisTemplate.opsForValue().get(String.format(IMAGE_KEY, fairytaleId, page));

        String ttsStatus = redisTemplate.opsForValue().get(String.format(TTS_KEY, fairytaleId, page));
        return DONE.equals(vocabStatus) && DONE.equals(imageStatus) &&
                ttsStatus != null && DONE.equals(ttsStatus.split("@")[0]);
    }

    // 삽화가 먼저 도착한 쪽: 지금 있는 본문 · 삽화(· 단어 · 음성)로 보낸다. 완료 집계와 Redis 키는 건드리지 않는다.
    private void sendImageReady(Long fairytaleId, int page) {
        List<Paragraph> paragraphs = paragraphRepository.findByFairytaleIdAndPage(fairytaleId, page);
        if (paragraphs.isEmpty()) return;

        Paragraph paragraph = paragraphs.getFirst();
        if (paragraph.getImageUrl() == null || paragraph.getImageUrl().isBlank()) return;

        log.info("[PAGE_IMAGE SEND] fairytaleId={}, page={}", fairytaleId, page);
        sseService.sendToClient(fairytaleId, "page_content", toEvent(fairytaleId, page, paragraph, ttsUrlOf(fairytaleId, page)));
    }

    private String ttsUrlOf(Long fairytaleId, int page) {
        String ttsStatus = redisTemplate.opsForValue().get(String.format(TTS_KEY, fairytaleId, page));
        if (ttsStatus == null) return null;
        String[] parts = ttsStatus.split("@", 2);
        return parts.length == 2 && DONE.equals(parts[0]) ? parts[1] : null;
    }

    private SseEventRes toEvent(Long fairytaleId, int page, Paragraph paragraph, String ttsUrl) {
        List<String> sentences = List.of(paragraph.getText().split("\n"));
        SseEventRes.Vocabulary vocab = wordEntryRepository.findByFairytaleIdAndPageNo(fairytaleId, page)
                .map(w -> new SseEventRes.Vocabulary(w.getWord(), w.getMeaning()))
                .orElse(null);
        return new SseEventRes(fairytaleId, page, sentences, vocab, paragraph.getImageUrl(), ttsUrl);
    }

    // sse전송. 세 작업이 모두 끝난 쪽을 보냈으면 true
    private boolean checkAndSend(Long fairytaleId, int page) {
        boolean both = isBothDone(fairytaleId, page);
        log.info("[CHECK] fairytaleId={}, page={}, isBothDone={}", fairytaleId, page, both);
        if (!both) return false;

        String ttsUrl = ttsUrlOf(fairytaleId, page);
        List<Paragraph> paragraphs = paragraphRepository.findByFairytaleIdAndPage(fairytaleId, page);

        if (paragraphs.isEmpty()) {
            sseService.sendToClient(fairytaleId, "error", "문단 데이터 없음");
            log.warn("SSE 발송 실패 - 문단 없음 fairytaleId={}, page={}", fairytaleId, page);
            return false;
        }

        SseEventRes event = toEvent(fairytaleId, page, paragraphs.getFirst(), ttsUrl);

        log.info("[PAGE_CONTENT SEND] fairytaleId={}, page={}", fairytaleId, page);
        sseService.sendToClient(fairytaleId, "page_content", event);

        redisTemplate.delete(String.format(VOCAB_KEY, fairytaleId, page));
        redisTemplate.delete(String.format(IMAGE_KEY, fairytaleId, page));
        redisTemplate.delete(String.format(TTS_KEY, fairytaleId, page));

        Long sent = redisTemplate.opsForValue().increment(String.format(SENT_KEY, fairytaleId));
        log.info("[SENT COUNT] fairytaleId={}, sent={}", fairytaleId, sent);
        checkAndSendDone(fairytaleId, sent);
        return true;
    }

    @Override
    public void markTotalPages(Long fairytaleId, int totalPages) {
        redisTemplate.opsForValue().set(String.format(TOTAL_KEY, fairytaleId), String.valueOf(totalPages));
        log.info("[TOTAL SET] fairytaleId={}, totalPages={}", fairytaleId, totalPages);
        String sentStr = redisTemplate.opsForValue().get(String.format(SENT_KEY, fairytaleId));
        long sent = sentStr == null ? 0L : Long.parseLong(sentStr);
        checkAndSendDone(fairytaleId, sent);
    }

    private void checkAndSendDone(Long fairytaleId, Long sent) {
        String totalStr = redisTemplate.opsForValue().get(String.format(TOTAL_KEY, fairytaleId));
        if (totalStr == null) return;

        if (sent >= Long.parseLong(totalStr)) {
            sseService.sendToClient(fairytaleId, "done", String.valueOf(fairytaleId));
            redisTemplate.delete(String.format(TOTAL_KEY, fairytaleId));
            redisTemplate.delete(String.format(SENT_KEY, fairytaleId));
            log.info("SSE done 전송 fairytaleId={}", fairytaleId);
        }
    }
}