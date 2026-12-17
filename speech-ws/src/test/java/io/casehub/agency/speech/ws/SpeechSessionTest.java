package io.casehub.agency.speech.ws;

import io.casehub.agency.agentic.yaml.compiler.CompiledSpeechPipeline;
import io.casehub.agency.agentic.yaml.compiler.FilterChain;
import io.casehub.agency.speech.ws.protocol.AvatarMessage;
import io.casehub.connectors.voice.model.PhonemeTiming;
import io.casehub.connectors.voice.model.SynthesisOptions;
import io.casehub.connectors.voice.model.SynthesisResult;
import io.casehub.connectors.voice.model.TranscriptionResult;
import io.casehub.connectors.voice.spi.CleanupConfig;
import io.casehub.connectors.voice.spi.RecognitionStream;
import io.casehub.connectors.voice.spi.StreamingSpeechToText;
import io.casehub.connectors.voice.spi.TextFilter;
import io.casehub.connectors.voice.spi.TextToSpeech;
import io.casehub.eidos.api.AssembledPrompt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpeechSessionTest {

    private StreamingSpeechToText sttService;
    private TextToSpeech          ttsService;
    private CleanupConfig                cleanupConfig;
    private CompiledSpeechPipeline       pipeline;
    private RecognitionStream            recognitionStream;
    private List<String>                 sentTextMessages;
    private List<byte[]>                 sentBinaryMessages;
    private SpeechSession                session;

    @BeforeEach
    void setUp() {
        sttService        = mock(StreamingSpeechToText.class);
        ttsService        = mock(TextToSpeech.class);
        cleanupConfig     = mock(CleanupConfig.class);
        recognitionStream = mock(RecognitionStream.class);

        when(sttService.startStream(any())).thenReturn(recognitionStream);
        when(cleanupConfig.apply(any())).thenAnswer(inv -> inv.getArgument(0));
        TextFilter cleanupDelegate = new TextFilter() {
            @Override public String apply(String text) { return cleanupConfig.apply(text); }
            @Override public String name() { return "cleanup-delegate"; }
            @Override public int destructiveness() { return 0; }
        };
        pipeline = new CompiledSpeechPipeline(FilterChain.of(cleanupDelegate), FilterChain.EMPTY, FilterChain.EMPTY);
        when(recognitionStream.partialResult()).thenReturn("");

        sentTextMessages   = new CopyOnWriteArrayList<>();
        sentBinaryMessages = new CopyOnWriteArrayList<>();
        session            = new SpeechSession(
                sttService, ttsService, pipeline,
                null,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add);
    }

    private void awaitTurnComplete() {
        await().atMost(5, TimeUnit.SECONDS)
               .until(() -> sentTextMessages.stream().anyMatch(s -> s.contains("\"type\":\"turnComplete\"")));
    }

    private void awaitError() {
        await().atMost(5, TimeUnit.SECONDS)
               .until(() -> sentTextMessages.stream().anyMatch(s -> s.contains("\"type\":\"error\"")));
    }

    private void awaitTurnOrError() {
        await().atMost(5, TimeUnit.SECONDS)
               .until(() -> sentTextMessages.stream().anyMatch(
                       s -> s.contains("\"type\":\"turnComplete\"") || s.contains("\"type\":\"error\"")));
    }


    @Test
    void malformedClientMessageIsAnsweredWithAnErrorAndTheSessionStaysOpen() {
        session.handleClientMessage("{not json");

        assertThat(sentTextMessages).hasSize(1);
        assertThat(sentTextMessages.get(0)).contains("\"type\":\"error\"");
        assertThat(session.isClosed()).isFalse();
        session.close();
    }

    @Test
    void jsonNullClientMessageIsAnsweredWithAnError() {
        session.handleClientMessage("null");

        assertThat(sentTextMessages).hasSize(1);
        assertThat(sentTextMessages.get(0)).contains("\"type\":\"error\"");
        session.close();
    }

    @Test
    void unknownClientMessageTypeIsAnsweredWithAnError() {
        session.handleClientMessage("{\"type\":\"teleport\"}");

        assertThat(sentTextMessages).hasSize(1);
        assertThat(sentTextMessages.get(0)).contains("\"type\":\"error\"");
        session.close();
    }

    @Test
    void serverOnlyMessageTypeFromClientIsAnsweredWithAnError() {
        session.handleClientMessage("{\"type\":\"transcript\",\"text\":\"spoofed\"}");

        assertThat(sentTextMessages).hasSize(1);
        assertThat(sentTextMessages.get(0)).contains("\"type\":\"error\"");
        session.close();
    }

    @Test
    void wellFormedClientMessageIsDispatched() {
        session.handleClientMessage("{\"type\":\"start\",\"sampleRate\":16000}");

        verify(sttService).startStream(any());
        session.close();
    }

    @Test
    void startCreatesRecognitionStream() {
        session.handleStart(new AvatarMessage.Start(16000));
        verify(sttService).startStream(any());
        session.close();
    }

    @Test
    void audioSamplesAreFedToRecognitionStream() {
        session.handleStart(new AvatarMessage.Start(16000));
        float[] samples = {0.1f, 0.2f, 0.3f};
        session.handleAudio(samples);
        verify(recognitionStream).acceptSamples(samples, 16000);
        session.close();
    }

    @Test
    void audioWithoutStartIsIgnored() {
        float[] samples = {0.1f, 0.2f};
        session.handleAudio(samples);
        verify(recognitionStream, never()).acceptSamples(any(), anyInt());
    }

    @Test
    void stopFinalizesAndSendsTranscript() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("hello world", "en", 0.95));

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();

        verify(recognitionStream).finalResult();
        verify(recognitionStream).close();
        assertThat(sentTextMessages).anySatisfy(json -> {
            assertThat(json).contains("\"type\":\"transcript\"");
            assertThat(json).contains("hello world");
        });
    }

    @Test
    void handleStopErrorDoesNotExposeExceptionMessage() {
        when(recognitionStream.finalResult()).thenThrow(
                new RuntimeException("JDBC connection pool exhausted at jdbc:postgresql://internal-db:5432/speech"));

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();

        awaitError();
        assertThat(sentTextMessages).anySatisfy(json -> {
            assertThat(json).contains("\"type\":\"error\"");
            assertThat(json).doesNotContain("JDBC");
            assertThat(json).doesNotContain("postgresql");
            assertThat(json).doesNotContain("internal-db");
        });
        session.close();
    }

    @Test
    void handleTextErrorDoesNotExposeExceptionMessage() {
        var failingSession = new SpeechSession(
                sttService, ttsService,
                new CompiledSpeechPipeline(
                        FilterChain.of(new TextFilter() {
                            @Override
                            public String apply(String text) {throw new RuntimeException("NullPointerException in io.casehub.internal.SecretService.decrypt");}

                            @Override
                            public String name()             {return "boom";}

                            @Override
                            public int destructiveness()     {return 0;}
                        }),
                        FilterChain.EMPTY, FilterChain.EMPTY),
                null,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add);

        failingSession.handleText("hello");

        awaitError();
        assertThat(sentTextMessages).anySatisfy(json -> {
            assertThat(json).contains("\"type\":\"error\"");
            assertThat(json).doesNotContain("NullPointerException");
            assertThat(json).doesNotContain("SecretService");
            assertThat(json).doesNotContain("decrypt");
        });
        failingSession.close();
    }


    @Test
    void stopAppliesCleanupPipeline() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("um hello world", "en", 0.9));
        when(cleanupConfig.apply("um hello world")).thenReturn("Hello world.");

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();

        assertThat(sentTextMessages).anySatisfy(json -> {
            assertThat(json).contains("\"type\":\"transcript\"");
            assertThat(json).contains("Hello world.");
        });
    }

    @Test
    void stopAppliesRealCleanupFiltersToSttOutput() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("UM HELLO WORLD UH THIS IS A TEST", "en", 0.9));

        TextFilter lowercaseFilter = new TextFilter() {
            public String apply(String t) {return t.toLowerCase();}

            public String name()          {return "lowercase";}

            public int destructiveness()  {return 0;}
        };
        TextFilter fillerFilter = new TextFilter() {
            public String apply(String t) {return t.replaceAll("(?i)\\bum\\b|\\buh\\b", "").replaceAll("\\s+", " ").trim();}

            public String name()          {return "filler";}

            public int destructiveness()  {return 1;}
        };
        var realCleanup = CleanupConfig.of(lowercaseFilter, fillerFilter);
        var realPipeline = new CompiledSpeechPipeline(FilterChain.of(realCleanup), FilterChain.EMPTY, FilterChain.EMPTY);

        session = new SpeechSession(
                sttService, ttsService, realPipeline,
                null,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add);

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();

        assertThat(sentTextMessages).anySatisfy(json -> {
            assertThat(json).contains("\"type\":\"transcript\"");
            assertThat(json).contains("hello world this is a test");
        });
    }


    @Test
    void stopWithResponseGeneratorProducesFullPipeline() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("hello", "en", 0.9));
        var phonemes = List.of(
                new PhonemeTiming("h", 0, 50),
                new PhonemeTiming("ɛ", 50, 120));
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1, 2, 3}, "wav", phonemes));

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                assembled -> "I hear you.",
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add);

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();
        awaitTurnComplete();

        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"transcript\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"segment\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"turnComplete\""));
        assertThat(sentTextMessages).noneSatisfy(json ->
                                                         assertThat(json).contains("\"type\":\"response\""));
        assertThat(sentTextMessages).noneSatisfy(json ->
                                                         assertThat(json).contains("\"type\":\"phonemes\""));
        assertThat(sentBinaryMessages).hasSize(1);
        // Binary frame now has 8-byte header prefix
        assertThat(sentBinaryMessages.get(0)).hasSize(8 + 3);
        assertThat(sentBinaryMessages.get(0)[0]).isEqualTo((byte) 1); // version
    }

    @Test
    void stopWithoutResponseGeneratorSendsError() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("hello", "en", 0.9));

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();
        awaitTurnOrError();

        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"error\""));
        assertThat(sentBinaryMessages).isEmpty();
    }

    @Test
    void stopWithoutStartSendsError() {
        session.handleStop();
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"error\""));
    }

    @Test
    void ttsRequestsPhonemes() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("test", "en", 0.9));
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{}, "wav", List.of()));

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                assembled -> "reply",
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add);

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();
        awaitTurnComplete();

        var captor = org.mockito.ArgumentCaptor.forClass(SynthesisOptions.class);
        verify(ttsService).synthesise(eq("reply"), captor.capture());
        assertThat(captor.getValue().includePhonemes()).isTrue();
    }

    @Test
    void closeReleasesRecognitionStream() {
        session.handleStart(new AvatarMessage.Start(16000));
        session.close();
        verify(recognitionStream).close();
    }

    @Test
    void closeWithoutStartIsHarmless() {
        session.close();
    }

    // --- Partial streaming tests ---

    @Test
    void startPollingSendsPartialMessages() {
        var callCount = new java.util.concurrent.atomic.AtomicInteger(0);
        when(recognitionStream.partialResult()).thenAnswer(inv -> {
            int n = callCount.incrementAndGet();
            if (n <= 2) {return "";}
            if (n <= 4) {return "hello";}
            return "hello world";
        });

        session.handleStart(new AvatarMessage.Start(16000));
        await().atMost(5, TimeUnit.SECONDS).until(() -> callCount.get() >= 6);
        session.handleStop();

        assertThat(sentTextMessages).anySatisfy(json -> {
            assertThat(json).contains("\"type\":\"partial\"");
            assertThat(json).contains("hello");
        });
    }

    @Test
    void partialDeduplicatesUnchangedText() {
        var callCount = new java.util.concurrent.atomic.AtomicInteger(0);
        when(recognitionStream.partialResult()).thenAnswer(inv -> {
            callCount.incrementAndGet();
            return "same text";
        });

        session.handleStart(new AvatarMessage.Start(16000));
        await().atMost(5, TimeUnit.SECONDS).until(() -> callCount.get() >= 5);
        session.handleStop();

        long partialCount = sentTextMessages.stream()
                                            .filter(json -> json.contains("\"type\":\"partial\""))
                                            .count();
        assertThat(partialCount).isEqualTo(1);
    }

    @Test
    void stopStopsPolling() {
        when(recognitionStream.partialResult()).thenReturn("");
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("done", "en", 0.9));

        session.handleStart(new AvatarMessage.Start(16000));
        await().atMost(1, TimeUnit.SECONDS).until(() -> !sentTextMessages.isEmpty());
        session.handleStop();
        awaitTurnOrError();

        int messagesAfterTurn = sentTextMessages.size();
        await().during(300, TimeUnit.MILLISECONDS).atMost(500, TimeUnit.MILLISECONDS)
               .untilAsserted(() -> assertThat(sentTextMessages).hasSize(messagesAfterTurn));
    }

    // --- sampleRate tests ---

    @Test
    void handleAudioUsesClientDeclaredSampleRate() {
        session.handleStart(new AvatarMessage.Start(48000));
        float[] samples = {0.5f};
        session.handleAudio(samples);
        verify(recognitionStream).acceptSamples(samples, 48000);
        session.close();
    }

    @Test
    void responseGeneratorReceivesAssembledPrompt() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("test input", "en", 0.9));
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{}, "wav", List.of()));

        var capturedPrompt = new AssembledPrompt[1];
        session = new SpeechSession(
                sttService, ttsService, pipeline,
                assembled -> {
                    capturedPrompt[0] = assembled;
                    return "reply";
                },
                new DefaultPromptAssembler("Custom system prompt"),
                sentTextMessages::add,
                sentBinaryMessages::add);

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();
        awaitTurnComplete();

        assertThat(capturedPrompt[0]).isNotNull();
        assertThat(capturedPrompt[0].systemPrompt()).isEqualTo("Custom system prompt");
        assertThat(capturedPrompt[0].userMessage()).contains("test input");
    }

    @Test
    void handleTextBypassesSttAndProducesFullPipeline() {
        var phonemes = List.of(new PhonemeTiming("h", 0, 50));
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1, 2}, "wav", phonemes));

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                assembled -> "LLM says hello.",
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add);

        session.handleText("Hi there");
        awaitTurnComplete();

        verify(sttService, never()).startStream(any());
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"transcript\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"segment\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"turnComplete\""));
        assertThat(sentTextMessages).noneSatisfy(json ->
                                                         assertThat(json).contains("\"type\":\"response\""));
        assertThat(sentTextMessages).noneSatisfy(json ->
                                                         assertThat(json).contains("\"type\":\"phonemes\""));
        assertThat(sentBinaryMessages).hasSize(1);
    }

    @Test
    void handleTextWithoutResponseGeneratorSendsError() {
        session.handleText("Hi");
        awaitTurnOrError();

        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"error\""));
        assertThat(sentBinaryMessages).isEmpty();
    }

    @Test
    void handleTextUsesNamedTtsModelFromRegistry() {
        var altTts = mock(TextToSpeech.class);
        when(altTts.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{9, 8}, "wav", List.of()));

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                assembled -> "response",
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of("sherpa:lessac-medium", altTts));

        session.handleText("Hello", null, "sherpa:lessac-medium");
        awaitTurnComplete();

        verify(altTts, atLeastOnce()).synthesise(any(), any());
        verify(ttsService, never()).synthesise(any(), any());
        assertThat(sentBinaryMessages).isNotEmpty();
    }

    @Test
    void handleTextFallsBackToDefaultTtsForUnknownModel() {
        var altTts = mock(TextToSpeech.class);
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1}, "wav", List.of()));

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                assembled -> "response",
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of("sherpa:lessac-medium", altTts));

        session.handleText("Hello", null, "unknown-model");
        awaitTurnComplete();

        verify(ttsService, atLeastOnce()).synthesise(any(), any());
        verify(altTts, never()).synthesise(any(), any());
    }

    @Test
    void handleTextFallsBackToDefaultTtsForNullModel() {
        var altTts = mock(TextToSpeech.class);
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1}, "wav", List.of()));

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                assembled -> "response",
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of("sherpa:lessac-medium", altTts));

        session.handleText("Hello", null, null);
        awaitTurnComplete();

        verify(ttsService, atLeastOnce()).synthesise(any(), any());
        verify(altTts, never()).synthesise(any(), any());
    }


// --- Pipeline callback tests ---

    @Test
    void handleTextWithNoOnResponseCallbackStillCleans() {
        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null, new DefaultPromptAssembler(null),
                sentTextMessages::add, sentBinaryMessages::add, java.util.Map.of(),
                null, null);

        session.handleText("tell me a limaric");

        verify(cleanupConfig).apply("tell me a limaric");
    }

    @Test
    void handleStopWithNoOnResponseCallbackStillCleans() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("tell me a limaric", "en", 0.9));

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null, new DefaultPromptAssembler(null),
                sentTextMessages::add, sentBinaryMessages::add, java.util.Map.of(),
                null, null);

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();

        verify(cleanupConfig).apply("tell me a limaric");
    }

    @Test
    void onResponseCalledAfterLlmResponse() {
        var responses = new CopyOnWriteArrayList<String>();
        session = new SpeechSession(
                sttService, ttsService, pipeline,
                prompt -> "I am a helpful avatar.",
                new DefaultPromptAssembler(null),
                sentTextMessages::add, sentBinaryMessages::add, java.util.Map.of(),
                responses::add,
                null);

        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[44], "en", List.of()));

        session.handleText("hello");
        awaitTurnComplete();

        assertThat(responses).containsExactly("I am a helpful avatar.");
    }

    @Test
    void vocabularyHintPassedToStartStream() {
        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null, new DefaultPromptAssembler(null),
                sentTextMessages::add, sentBinaryMessages::add, java.util.Map.of(),
                null,
                () -> "limerick poetry nantucket");

        session.handleStart(new AvatarMessage.Start(16000));

        var captor = org.mockito.ArgumentCaptor.forClass(
                io.casehub.connectors.voice.model.TranscriptionOptions.class);
        verify(sttService).startStream(captor.capture());
        assertThat(captor.getValue().vocabularyHint()).isEqualTo("limerick poetry nantucket");
        session.close();
    }

    @Test
    void noCallbacksLeavesTextUnchanged() {
        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null, new DefaultPromptAssembler(null),
                sentTextMessages::add, sentBinaryMessages::add, java.util.Map.of(),
                null, null);

        session.handleText("limaric");

        verify(cleanupConfig).apply("limaric");
    }


// --- Streaming generator path tests (the path the demo actually uses) ---

    @Test
    void stopWithStreamingGeneratorSendsTranscriptAndResponse() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("hello streaming", "en", 0.9));
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1, 2, 3}, "wav", List.of()));

        SpeechSession.StreamingResponseGenerator streamGen = (prompt, onSentence) -> {
            onSentence.accept("Streamed reply.");
            return "Streamed reply.";
        };

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null,
                streamGen,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of(),
                null, null, null);

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();
        awaitTurnComplete();

        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"transcript\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"segment\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"turnComplete\""));
        assertThat(sentTextMessages).noneSatisfy(json ->
                                                         assertThat(json).contains("\"type\":\"response\""));
        assertThat(sentBinaryMessages).isNotEmpty();
    }

    @Test
    void stopWithStreamingGeneratorSendsTurnComplete() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("timing test", "en", 0.9));
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1}, "wav", List.of()));

        SpeechSession.StreamingResponseGenerator streamGen = (prompt, onSentence) -> {
            onSentence.accept("Reply.");
            return "Reply.";
        };

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null,
                streamGen,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of(),
                null, null, null);

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();
        awaitTurnComplete();

        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"turnComplete\""));
    }

    @Test
    void stopWithStreamingGeneratorPrefersStreamingOverNonStreaming() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("which path", "en", 0.9));
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1}, "wav", List.of()));

        var streamingCalled    = new java.util.concurrent.atomic.AtomicBoolean(false);
        var nonStreamingCalled = new java.util.concurrent.atomic.AtomicBoolean(false);

        SpeechSession.StreamingResponseGenerator streamGen = (prompt, onSentence) -> {
            streamingCalled.set(true);
            onSentence.accept("Streamed.");
            return "Streamed.";
        };
        java.util.function.Function<AssembledPrompt, String> nonStreamGen = prompt -> {
            nonStreamingCalled.set(true);
            return "Non-streamed.";
        };

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                nonStreamGen,
                streamGen,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of(),
                null, null, null);

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();
        awaitTurnComplete();

        assertThat(streamingCalled.get()).as("streaming generator should be used").isTrue();
        assertThat(nonStreamingCalled.get()).as("non-streaming generator should NOT be used").isFalse();
    }

    @Test
    void stopWithStreamingGeneratorSynthesisesEachSentence() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("multi sentence", "en", 0.9));
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1}, "wav", List.of()));

        SpeechSession.StreamingResponseGenerator streamGen = (prompt, onSentence) -> {
            onSentence.accept("First sentence.");
            onSentence.accept("Second sentence.");
            return "First sentence. Second sentence.";
        };

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null,
                streamGen,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of(),
                null, null, null);

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();
        awaitTurnComplete();

        // TTS should be called once per sentence callback
        org.mockito.Mockito.verify(ttsService, org.mockito.Mockito.times(2)).synthesise(any(), any());
        assertThat(sentBinaryMessages).hasSize(2);
    }

    @Test
    void stopWithStreamingGeneratorUsesSelectedTtsModel() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("model test", "en", 0.9));

        var altTts = mock(TextToSpeech.class);
        when(altTts.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{9}, "wav", List.of()));

        SpeechSession.StreamingResponseGenerator streamGen = (prompt, onSentence) -> {
            onSentence.accept("Reply.");
            return "Reply.";
        };

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null,
                streamGen,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of("kokoro:af_heart", altTts),
                null, null, null);

        session.handleStart(new AvatarMessage.Start(16000, null, "kokoro:af_heart"));
        session.handleStop();
        awaitTurnComplete();

        verify(altTts, atLeastOnce()).synthesise(any(), any());
        verify(ttsService, never()).synthesise(any(), any());
    }


    @Test
    void handleTextWithStreamingGeneratorProducesFullPipeline() {
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1, 2}, "wav", List.of()));

        SpeechSession.StreamingResponseGenerator streamGen = (prompt, onSentence) -> {
            onSentence.accept("Streamed text reply.");
            return "Streamed text reply.";
        };

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null,
                streamGen,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of(),
                null, null, null);

        session.handleText("Hello from text");
        awaitTurnComplete();

        verify(sttService, never()).startStream(any());
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"transcript\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"segment\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"turnComplete\""));
        assertThat(sentTextMessages).noneSatisfy(json ->
                                                         assertThat(json).contains("\"type\":\"response\""));
        assertThat(sentBinaryMessages).isNotEmpty();
    }

    @Test
    void handleTextWithStreamingGeneratorSendsTurnComplete() {
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1}, "wav", List.of()));

        SpeechSession.StreamingResponseGenerator streamGen = (prompt, onSentence) -> {
            onSentence.accept("Reply.");
            return "Reply.";
        };

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null,
                streamGen,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of(),
                null, null, null);

        session.handleText("Timing check");
        awaitTurnComplete();

        assertThat(sentTextMessages).anySatisfy(json ->
                assertThat(json).contains("\"type\":\"turnComplete\""));
    }

// --- Full demo configuration: streaming + speaker ID + cleanup ---

    @Test
    void stopWithStreamingAndSpeakerServicesSendsFullPipeline() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("hello with speaker", "en", 0.9));
        when(ttsService.synthesise(any(), any())).thenReturn(
                new SynthesisResult(new byte[]{1, 2}, "wav", List.of()));

        SpeechSession.StreamingResponseGenerator streamGen = (prompt, onSentence) -> {
            onSentence.accept("Response with speaker.");
            return "Response with speaker.";
        };

        var extractor = mock(io.casehub.connectors.voice.spi.SpeakerEmbeddingExtractor.class);
        var registry  = mock(io.casehub.connectors.voice.spi.SpeakerRegistry.class);
        when(extractor.extract(any(), eq(16000))).thenReturn(
                new io.casehub.connectors.voice.model.SpeakerEmbedding(new float[192], 192));
        when(registry.identify(any(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(java.util.Optional.of(
                        new io.casehub.connectors.voice.model.SpeakerMatch("Mark", 0.85)));

        session = new SpeechSession(
                sttService, ttsService, pipeline,
                null,
                streamGen,
                new DefaultPromptAssembler(null),
                sentTextMessages::add,
                sentBinaryMessages::add,
                java.util.Map.of(),
                null, null, null);
        session.withSpeakerServices(extractor, registry);

        session.handleStart(new AvatarMessage.Start(16000));
        float[] audio = new float[24000];
        java.util.Arrays.fill(audio, 0.1f);
        session.handleAudio(audio);
        session.handleStop();
        awaitTurnComplete();

        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"transcript\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"speakerIdentified\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"segment\""));
        assertThat(sentTextMessages).anySatisfy(json ->
                                                        assertThat(json).contains("\"type\":\"turnComplete\""));
        assertThat(sentTextMessages).noneSatisfy(json ->
                                                         assertThat(json).contains("\"type\":\"response\""));
    }


// --- Pipeline filter integration test ---

    @Test
    void correctionIsNowAPipelineStepNotAConstructorParameter() {
        when(recognitionStream.finalResult()).thenReturn(
                new TranscriptionResult("can you read me a limerick", "en", 0.9));

        TextFilter correctionFilter = new TextFilter() {
            @Override
            public String apply(String text) {return text.replace("limerick", "lemon rick");}

            @Override
            public String name()             {return "correction";}

            @Override
            public int destructiveness()     {return 1;}
        };
        var correctionPipeline = new CompiledSpeechPipeline(
                FilterChain.of(correctionFilter), FilterChain.EMPTY, FilterChain.EMPTY);
        session = new SpeechSession(
                sttService, ttsService, correctionPipeline,
                null, new DefaultPromptAssembler(null),
                sentTextMessages::add, sentBinaryMessages::add);

        session.handleStart(new AvatarMessage.Start(16000));
        session.handleStop();

        assertThat(sentTextMessages).anySatisfy(json -> {
            assertThat(json).contains("\"type\":\"transcript\"");
            assertThat(json).contains("lemon rick");
        });
    }

}
