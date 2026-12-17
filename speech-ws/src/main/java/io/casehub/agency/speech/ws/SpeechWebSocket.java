package io.casehub.agency.speech.ws;

import io.casehub.agency.agentic.yaml.compiler.CompiledSpeechPipeline;
import io.casehub.agency.speech.CorrectionHooks;
import io.casehub.agency.speech.TtsModelRegistry;
import io.casehub.agency.speech.ws.protocol.AvatarMessage;
import io.casehub.agency.speech.ws.protocol.MessageCodec;
import io.casehub.connectors.voice.spi.StreamingSpeechToText;
import io.casehub.connectors.voice.spi.TextToSpeech;
import io.casehub.eidos.api.AssembledPrompt;
import io.quarkus.websockets.next.OnBinaryMessage;
import io.quarkus.websockets.next.OnClose;
import io.quarkus.websockets.next.OnOpen;
import io.quarkus.websockets.next.OnTextMessage;
import io.quarkus.websockets.next.WebSocket;
import io.quarkus.websockets.next.WebSocketConnection;
import jakarta.inject.Inject;

import java.nio.ByteOrder;

@WebSocket(path = "/ws/avatar")
public class SpeechWebSocket {

    @Inject
    StreamingSpeechToText sttService;

    @Inject
    TextToSpeech ttsService;

    @Inject
    CompiledSpeechPipeline pipeline;

    @Inject
    AvatarConfig avatarConfig;

    @Inject
    jakarta.enterprise.inject.Instance<io.casehub.platform.agent.AgentProvider> agentProvider;


    @Inject
    jakarta.enterprise.inject.Instance<TtsModelRegistry> ttsRegistry;
    @Inject
    jakarta.enterprise.inject.Instance<CorrectionHooks>  correctionHooks;

    @Inject
    jakarta.enterprise.inject.Instance<io.casehub.connectors.voice.spi.SpeakerEmbeddingExtractor> embeddingExtractor;

    @Inject
    jakarta.enterprise.inject.Instance<io.casehub.connectors.voice.spi.SpeakerRegistry> speakerRegistryInstance;

    @Inject
    jakarta.enterprise.inject.Instance<io.casehub.agency.speech.AvatarCognition> avatarCognition;

    @Inject
    jakarta.enterprise.inject.Instance<SpeechConnectionGuard> connectionGuard;

    @Inject
    jakarta.enterprise.inject.Instance<io.casehub.agency.agentic.yaml.spec.EndpointDetectionSpec> endpointDetectionSpec;

    @Inject
    jakarta.enterprise.inject.Instance<io.casehub.agency.agentic.yaml.spec.InterruptSpec> interruptSpec;

    private final java.util.concurrent.ConcurrentHashMap<String, SpeechSession> sessions = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Thread> proactiveThreads = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, SilenceAttentionPolicy> attentionPolicies = new java.util.concurrent.ConcurrentHashMap<>();

    private static final System.Logger LOG = System.getLogger("speech-ws");


    private volatile io.casehub.agency.speech.PerformanceVocabulary performanceVocabulary;

    private io.casehub.agency.speech.PerformanceVocabulary loadVocabulary() {
        if (performanceVocabulary != null) {return performanceVocabulary;}
        var is = Thread.currentThread().getContextClassLoader()
                       .getResourceAsStream("META-INF/resources/animations/avatar-performance.json");
        if (is != null) {
            performanceVocabulary = new JsonPerformanceVocabulary(is);
        }
        return performanceVocabulary;
    }

    /** RFC 6455 close code: the endpoint is refusing the connection as a matter of policy. */
    private static final int POLICY_VIOLATION = 1008;
    /** RFC 6455 close code: the endpoint hit a condition that stopped it serving the connection. */
    private static final int INTERNAL_ERROR = 1011;

    @OnOpen
    public void onOpen(WebSocketConnection connection) {
        if (!admit(connection)) {
            return;
        }
        try {
            String connId = connection.id();
            LOG.log(System.Logger.Level.INFO, "WebSocket onOpen connId={0}", connId);
            // Built first: a misconfigured limit must fail the open before cognition is initialised
            // or a proactive thread is started for a session that will never be registered.
            var limits = new InputLimits(
                    avatarConfig.allowedLlmModels().orElse(java.util.Set.of()),
                    avatarConfig.minSampleRate(),
                    avatarConfig.maxSampleRate());
            var vocab          = loadVocabulary();
            var gestureSection = vocab != null ? new GesturePromptSection(vocab) : null;
            var assembler = new DefaultPromptAssembler(
                    avatarConfig.systemPrompt().orElse(null), gestureSection);

            java.util.function.Function<AssembledPrompt, String> generator    = null;
            SpeechSession.StreamingResponseGenerator             streamingGen = null;
            try {
                if (agentProvider.isResolvable()) {
                    var agent = agentProvider.get();
                    generator = prompt -> {
                        var config = prompt.model() != null
                                     ? io.casehub.platform.agent.AgentSessionConfig.of(
                                prompt.systemPrompt(), prompt.userMessage(), prompt.model())
                                     : io.casehub.platform.agent.AgentSessionConfig.of(
                                prompt.systemPrompt(), prompt.userMessage());
                        return agent.invoke(config)
                                    .filter(e -> e instanceof io.casehub.platform.agent.AgentEvent.TextDelta)
                                    .map(e -> ((io.casehub.platform.agent.AgentEvent.TextDelta) e).text())
                                    .collect().asList()
                                    .map(parts -> String.join("", parts))
                                    .await().atMost(java.time.Duration.ofSeconds(60));
                    };

                    streamingGen = (prompt, onSentence) -> {
                        var config = prompt.model() != null
                                     ? io.casehub.platform.agent.AgentSessionConfig.of(
                                prompt.systemPrompt(), prompt.userMessage(), prompt.model())
                                     : io.casehub.platform.agent.AgentSessionConfig.of(
                                prompt.systemPrompt(), prompt.userMessage());
                        var buffer   = new StringBuilder();
                        var fullText = new StringBuilder();

                        agent.invoke(config)
                             .filter(e -> e instanceof io.casehub.platform.agent.AgentEvent.TextDelta)
                             .map(e -> ((io.casehub.platform.agent.AgentEvent.TextDelta) e).text())
                             .onItem().invoke(delta -> {
                                 fullText.append(delta);
                                 buffer.append(delta);
                                 int boundary = findSentenceBoundary(buffer);
                                 while (boundary > 0) {
                                     String sentence = buffer.substring(0, boundary).trim();
                                     buffer.delete(0, boundary);
                                     if (!sentence.isEmpty()) {
                                         onSentence.accept(sentence);
                                     }
                                     boundary = findSentenceBoundary(buffer);
                                 }
                             })
                             .collect().last()
                             .await().atMost(java.time.Duration.ofSeconds(120));

                        if (!buffer.isEmpty()) {
                            String remaining = buffer.toString().trim();
                            if (!remaining.isEmpty()) {
                                onSentence.accept(remaining);
                            }
                        }
                        return fullText.toString();
                    };
                }
            } catch (Exception e) {
                System.getLogger("speech-ws").log(System.Logger.Level.WARNING,
                                                  "LLM provider unavailable — text responses disabled: " + e.getMessage());
            }

            CorrectionHooks hooks = correctionHooks.isResolvable() ? correctionHooks.get() : null;

            // Wrap the assembler with cognition before constructing the session, so the
            // subject ID supplier references the single session instance — not a discarded copy.
            io.casehub.agency.speech.SpeechPromptAssembler effectiveAssembler = assembler;
            var                                            sessionRef         = new java.util.concurrent.atomic.AtomicReference<SpeechSession>();
            boolean cognitionAvailable = avatarCognition.isResolvable()
                                         && avatarConfig.agentId().isPresent()
                                         && avatarConfig.tenantId().isPresent();
            io.casehub.agency.speech.AvatarCognition cog      = null;
            String                                   agentId  = null;
            String                                   tenantId = null;
            if (cognitionAvailable) {
                cog                = avatarCognition.get();
                agentId            = avatarConfig.agentId().get();
                tenantId           = avatarConfig.tenantId().get();
                effectiveAssembler = cog.wrapAssembler(assembler, agentId, tenantId,
                                                       () -> {
                                                           var s = sessionRef.get();
                                                           return s != null ? s.currentSubjectId() : "anonymous";
                                                       });
            }

            var session = new SpeechSession(
                    sttService, ttsService, pipeline,
                    generator,
                    streamingGen,
                    effectiveAssembler,
                    text -> connection.sendTextAndAwait(text),
                    data -> connection.sendBinaryAndAwait(data),
                    ttsRegistry.isResolvable() ? ttsRegistry.get().models() : java.util.Map.of(),
                    hooks != null ? hooks.onResponse() : null,
                    hooks != null ? hooks.vocabularyHintSupplier() : null,
                    vocab);
            sessionRef.set(session);

            // Register early so onClose can find and release the session if the client
            // disconnects while the remaining setup is still running.
            sessions.put(connId, session);

            if (embeddingExtractor.isResolvable() && speakerRegistryInstance.isResolvable()) {
                session.withSpeakerServices(embeddingExtractor.get(), speakerRegistryInstance.get());
            }

            if (cognitionAvailable) {
                session.withAvatarCognition(cog, agentId, tenantId);
                cog.initialize(agentId, tenantId);
                startProactiveTick(connId, session, cog, agentId, tenantId,
                                   avatarConfig.proactiveTickIntervalSeconds(),
                                   text -> connection.sendTextAndAwait(text));
            } else if (avatarConfig.attentionEnabled()) {
                var policy = new SilenceAttentionPolicy(
                        session.floorState(),
                        text -> connection.sendTextAndAwait(text),
                        avatarConfig.attentionSubtleSeconds(),
                        avatarConfig.attentionStrongSeconds());
                attentionPolicies.put(connId, policy);
                policy.start();
            }
            session.setMinPlaybackRate(avatarConfig.minPlaybackRate());
            session.withInputLimits(limits);

            if (endpointDetectionSpec.isResolvable()) {
                var epSpec = endpointDetectionSpec.get();
                if (epSpec.enabled()) {
                    session.withEndpointPolicy(
                            new io.casehub.agency.speech.ws.SilenceEndpointPolicy(
                                    epSpec.silenceThresholdMs() != null ? epSpec.silenceThresholdMs() : 500,
                                    epSpec.minSpeechMs() != null ? epSpec.minSpeechMs() : 300));
                }
            }
            if (interruptSpec.isResolvable()) {
                var irSpec = interruptSpec.get();
                if (irSpec.enabled() && !irSpec.cannedResponses().isEmpty()) {
                    if (irSpec.preSynthesise()) {
                        var preSynth = irSpec.cannedResponses().stream()
                                             .map(text -> ttsService.synthesise(text,
                                                                                new io.casehub.connectors.voice.model.SynthesisOptions(null, null, "wav", false))
                                                                    .audioData())
                                             .toList();
                        session.withCannedResponses(preSynth);
                    }
                }
            }

            LOG.log(System.Logger.Level.INFO, "WebSocket session initialized connId={0}", connId);
        } catch (Exception e) {
            LOG.log(System.Logger.Level.ERROR, "WebSocket onOpen failed: " + e.getMessage(), e);
            releaseConnectionState(connection.id());
            try {
                connection.sendTextAndAwait(MessageCodec.encode(
                        new AvatarMessage.Error("The avatar session could not be started")));
            } catch (Exception sendFailure) {
                LOG.log(System.Logger.Level.DEBUG, "Could not report the failed open to the client", sendFailure);
            }
            close(connection, INTERNAL_ERROR, "Session could not be started");
        }
    }

    /**
     * Asks the {@link SpeechConnectionGuard} whether this connection may proceed, and closes it
     * when it may not. A guard that throws is treated as a refusal.
     */
    private boolean admit(WebSocketConnection connection) {
        SpeechConnectionGuard.Decision decision;
        try {
            var handshake = connection.handshakeRequest();
            var request = new SpeechConnectionGuard.ConnectionRequest(
                    handshake.path() != null ? handshake.path() : "",
                    handshake.query(),
                    handshake.headers());
            decision = guard().check(request);
        } catch (Exception e) {
            LOG.log(System.Logger.Level.ERROR, "Connection guard failed; refusing connId=" + connection.id(), e);
            close(connection, INTERNAL_ERROR, "Connection could not be checked");
            return false;
        }
        if (decision instanceof SpeechConnectionGuard.Deny deny) {
            LOG.log(System.Logger.Level.WARNING, "WebSocket connection refused connId={0}: {1}",
                    connection.id(), deny.reason());
            close(connection, POLICY_VIOLATION, "Connection refused");
            return false;
        }
        return true;
    }

    private SpeechConnectionGuard guard() {
        // Only the absence of a guard selects the default. Two guard beans is a configuration
        // error: get() throws, admit() refuses the connection, and the default (which does not
        // authenticate) is never substituted for a guard the application meant to have.
        if (connectionGuard == null || connectionGuard.isUnsatisfied()) {
            return new SameOriginConnectionGuard(avatarConfig.allowedOrigins().orElse(java.util.Set.of()));
        }
        return connectionGuard.get();
    }

    private static void close(WebSocketConnection connection, int code, String message) {
        try {
            connection.closeAndAwait(new io.quarkus.websockets.next.CloseReason(code, message));
        } catch (Exception e) {
            LOG.log(System.Logger.Level.DEBUG, "Closing the connection failed", e);
        }
    }

    /** Drops whatever a connection registered: its session, proactive thread and attention policy. */
    private void releaseConnectionState(String connId) {
        var session = sessions.remove(connId);
        if (session != null) {
            session.close();
        }
        var thread = proactiveThreads.remove(connId);
        if (thread != null) {
            thread.interrupt();
        }
        var policy = attentionPolicies.remove(connId);
        if (policy != null) {
            policy.stop();
        }
    }

    private void startProactiveTick(String connId, SpeechSession session,
                                     io.casehub.agency.speech.AvatarCognition cog,
                                     String agentId, String tenantId, int intervalSeconds,
                                     java.util.function.Consumer<String> textSink) {
        var moodMapper = cog.providesAffect() ? new MoodMapper() : null;
        var thread = Thread.ofVirtual().name("avatar-proactive").start(() -> {
            while (!session.isClosed()) {
                try {
                    Thread.sleep(java.time.Duration.ofSeconds(intervalSeconds));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (session.isClosed()) return;
                try {
                    cog.tick(agentId, tenantId, java.util.Set.of(session.currentSubjectId()));
                    if (moodMapper != null) {
                        var affect = cog.currentAffect(agentId, tenantId);
                        if (affect != null) {
                            String prev = moodMapper.current();
                            String mapped = moodMapper.map(affect, System.currentTimeMillis());
                            if (mapped != null && !mapped.equals(prev)) {
                                textSink.accept(
                                        MessageCodec.encode(new AvatarMessage.Mood(mapped)));
                            }
                        }
                    }
                    if (!session.shouldSuppressProactive()) {
                        String channelContext = "Channel: WebSocket speech session\nTurn count: "
                                + session.historySize() + "\nSpeaker: " + session.currentSubjectId();
                        String content = cog.evaluateProactive(agentId, tenantId, channelContext);
                        if (content != null) {
                            session.handleProactiveSpeech(content);
                        }
                    }
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        });
        proactiveThreads.put(connId, thread);
    }

    @OnTextMessage
    public void onText(WebSocketConnection connection, String message) {
        var session = sessions.get(connection.id());
        if (session == null || session.isClosed()) {
            LOG.log(System.Logger.Level.WARNING, "onText with no active session connId={0}", connection.id());
            return;
        }
        session.handleClientMessage(message);
    }

    @OnBinaryMessage
    public void onBinary(WebSocketConnection connection, byte[] data) {
        var session = sessions.get(connection.id());
        if (session == null) return;
        var     floatBuf = java.nio.ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float[] samples  = new float[floatBuf.remaining()];
        floatBuf.get(samples);
        session.handleAudio(samples);
    }

    @OnClose
    public void onClose(WebSocketConnection connection) {
        String connId = connection.id();
        LOG.log(System.Logger.Level.INFO, "WebSocket onClose connId={0}", connId);
        releaseConnectionState(connId);
    }

    private static int findSentenceBoundary(StringBuilder buffer) {
        for (int i = 0; i < buffer.length() - 1; i++) {
            char c = buffer.charAt(i);
            if ((c == '.' || c == '!' || c == '?') && Character.isWhitespace(buffer.charAt(i + 1))) {
                return i + 1;
            }
        }
        return -1;
    }

}
