package com.aims.gateway.controller.interview;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aims.agent.InterviewPlanGenerator;
import com.aims.core.common.ErrorCode;
import com.aims.core.common.exception.AiException;
import com.aims.core.common.exception.BizException;
import com.aims.core.interview.InterviewPlan;
import com.aims.infra.persistence.dto.RagSearchResponse;
import com.aims.infra.persistence.entity.*;
import com.aims.infra.persistence.messaging.EvaluationMessageProducer;
import com.aims.infra.persistence.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class InterviewPlanFailureTest {
    @Mock InterviewSessionService sessions;
    @Mock InterviewRoundService rounds;
    @Mock PositionService positions;
    @Mock ResumeService resumes;
    @Mock CandidateService candidates;
    @Mock ResumeSummaryBuilder summary;
    @Mock QuestionRagService rag;
    @Mock InterviewPlanGenerator generator;
    @Mock InterviewSessionStore store;
    @Mock EvaluationMessageProducer producer;
    @Mock ObjectMapper json;
    @Mock PasswordEncoder encoder;
    @Mock ProctorEventService proctor;
    @InjectMocks InterviewController controller;

    private InterviewSessionEntity session(String status) {
        InterviewSessionEntity s = new InterviewSessionEntity();
        s.setId(1L);
        s.setStatus(status);
        s.setResumeId(2L);
        s.setPositionId(3L);
        when(sessions.getById(1L)).thenReturn(s);
        return s;
    }

    private void claim() {
        PositionEntity p = new PositionEntity();
        p.setTitle("Java");
        p.setJdText("JD");
        when(positions.getById(3L)).thenReturn(p);
        when(sessions.tryStartPlan(1L)).thenReturn(true);
        ResumeEntity r = new ResumeEntity();
        r.setCandidateName("Test");
        when(resumes.getById(2L)).thenReturn(r);
    }

    @Test
    void embeddingAuthFailureEndsPlanningAndHidesSensitiveText() {
        session("CREATED");
        claim();
        when(rag.search("JD", 10))
                .thenThrow(
                        new AiException(
                                ErrorCode.EMBEDDING_FAILED,
                                "private resume",
                                new RuntimeException("401 invalid_api_key secret-value")));
        BizException ex = assertThrows(BizException.class, () -> controller.plan(1L, null));
        assertTrue(ex.getMessage().contains("向量检索模型鉴权失败"));
        assertFalse(ex.getMessage().contains("secret-value"));
        assertFalse(ex.getMessage().contains("private resume"));
        verify(sessions).failPlan(1L, ex.getMessage());
        verifyNoInteractions(generator);
        verify(sessions, never()).completePlan(anyLong(), anyString(), anyBoolean());
    }

    @Test
    void missingConfigurationEndsPlanningWithActionableMessage() {
        session("CREATED");
        claim();
        when(rag.search("JD", 10)).thenThrow(new AiException(ErrorCode.MODEL_TIER_UNSUPPORTED));
        BizException ex = assertThrows(BizException.class, () -> controller.plan(1L, null));
        assertTrue(ex.getMessage().contains("尚未配置"));
        verify(sessions).failPlan(1L, ex.getMessage());
    }

    private void ragSuccess() {
        when(rag.search("JD", 10)).thenReturn(new RagSearchResponse<>(List.of(), null));
        when(summary.build(any())).thenReturn("summary");
    }

    @Test
    void chatFailureAlsoEndsPlanning() {
        session("CREATED");
        claim();
        ragSuccess();
        when(generator.generate(any(), any(), any(), any(), any(), anyInt(), any(), anyInt()))
                .thenThrow(new AiException(ErrorCode.MODEL_CALL_FAILED, "429 rate_limit"));
        BizException ex = assertThrows(BizException.class, () -> controller.plan(1L, null));
        assertTrue(ex.getMessage().contains("面试计划模型请求受限"));
        verify(sessions).failPlan(1L, ex.getMessage());
    }

    @Test
    void failedUnstartedPlanCanBeRetriedSuccessfully() throws Exception {
        InterviewSessionEntity s = session("FAILED");
        claim();
        ragSuccess();
        InterviewPlan plan = mock(InterviewPlan.class);
        when(generator.generate(any(), any(), any(), any(), any(), anyInt(), any(), anyInt()))
                .thenReturn(plan);
        when(json.writeValueAsString(plan)).thenReturn("{}");
        when(sessions.completePlan(1L, "{}", false))
                .thenAnswer(
                        invocation -> {
                            s.setStatus("READY");
                            s.setPlanJson("{}");
                            return true;
                        });
        assertEquals(
                com.aims.core.session.SessionStatus.READY,
                controller.plan(1L, null).data().status());
        verify(sessions).completePlan(1L, "{}", false);
        verify(sessions, never()).failPlan(anyLong(), anyString());
    }

    @Test
    void failureAfterInterviewStartedCannotRegeneratePlan() {
        session("FAILED").setStartedAt(Instant.now());
        assertThrows(BizException.class, () -> controller.plan(1L, null));
        verify(sessions, never()).tryStartPlan(anyLong());
        verifyNoInteractions(generator);
    }

    @Test
    void existingPlanCannotBeOverwrittenByRetry() {
        session("FAILED").setPlanJson("{}");
        assertThrows(BizException.class, () -> controller.plan(1L, null));
        verify(sessions, never()).tryStartPlan(anyLong());
    }

    @Test
    void duplicateClaimDoesNotFailTheWinningRequest() {
        session("CREATED");
        when(positions.getById(3L)).thenReturn(new PositionEntity());
        when(sessions.tryStartPlan(1L)).thenReturn(false);
        assertThrows(BizException.class, () -> controller.plan(1L, null));
        verify(sessions, never()).failPlan(anyLong(), anyString());
        verifyNoInteractions(rag, generator);
    }

    @Test
    void timeoutStopsWaitingAndLateResultCannotWritePlan() throws Exception {
        session("CREATED");
        claim();
        ReflectionTestUtils.setField(controller, "planTimeoutSeconds", 1L);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        when(rag.search("JD", 10))
                .thenAnswer(
                        invocation -> {
                            // 模拟不能及时响应中断的下游，迟到结果仍不应写库。
                            while (release.getCount() > 0) {
                                try {
                                    release.await();
                                } catch (InterruptedException ignored) {
                                }
                            }
                            done.countDown();
                            throw new RuntimeException("late failure");
                        });
        try {
            BizException ex = assertThrows(BizException.class, () -> controller.plan(1L, null));
            assertTrue(ex.getMessage().contains("超时"));
            verify(sessions).failPlan(1L, ex.getMessage());
        } finally {
            release.countDown();
        }
        assertTrue(done.await(2, TimeUnit.SECONDS));
        verify(sessions, never()).completePlan(anyLong(), anyString(), anyBoolean());
        verifyNoInteractions(generator);
    }

    @Test
    void cannotStartWhileGeneratingPlan() {
        session("PLANNING");
        assertThrows(BizException.class, () -> controller.start(1L));
        verify(sessions, never()).markStarted(anyLong());
    }

    @Test
    void readyPlanCanStart() {
        session("READY").setPlanJson("{}");
        assertNotNull(controller.start(1L));
        verify(sessions).updateStatus(1L, com.aims.core.session.SessionStatus.IN_PROGRESS);
        verify(sessions).markStarted(1L);
    }
}
