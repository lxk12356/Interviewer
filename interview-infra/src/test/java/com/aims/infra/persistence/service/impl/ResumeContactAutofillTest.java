package com.aims.infra.persistence.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aims.ai.facade.AiChatFacade;
import com.aims.ai.router.ModelRouter;
import com.aims.ai.router.ModelTier;
import com.aims.core.resume.ParsedResume;
import com.aims.infra.persistence.entity.CandidateEntity;
import com.aims.infra.persistence.entity.ResumeEntity;
import com.aims.infra.persistence.mapper.ResumeMapper;
import com.aims.infra.persistence.service.CandidateService;
import com.aims.infra.persistence.service.ResumeExperienceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.MinioClient;
import java.util.List;
import org.junit.jupiter.api.Test;

class ResumeContactAutofillTest {
    @Test
    void parsingUsesUncappedCallAndFillsMissingContact() {
        ResumeMapper mapper = mock(ResumeMapper.class);
        AiChatFacade ai = mock(AiChatFacade.class);
        CandidateService candidates = mock(CandidateService.class);
        ResumeEntity entity = new ResumeEntity();
        entity.setId(1L);
        entity.setCandidateName("Manual name");
        entity.setPhone("10000");
        entity.setEmail("manual@example.test");
        entity.setRawText("Synthetic resume");
        when(mapper.claimParse(1L)).thenReturn(1);
        when(mapper.selectById(1L)).thenReturn(entity);
        ParsedResume parsed =
                new ParsedResume(
                        " Extracted name ",
                        " 20000 ",
                        " extracted@example.test ",
                        1,
                        null,
                        null,
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of());
        when(ai.callForEntityWithoutOutputLimit(
                        eq(ModelTier.ECONOMY), anyString(), anyString(), eq(ParsedResume.class)))
                .thenReturn(parsed);
        CandidateEntity candidate = new CandidateEntity();
        candidate.setId(2L);
        when(candidates.findOrCreate("Manual name", "10000", "manual@example.test"))
                .thenReturn(candidate);
        ResumeServiceImpl service =
                new ResumeServiceImpl(
                        mapper,
                        mock(MinioClient.class),
                        ai,
                        mock(ModelRouter.class),
                        new ObjectMapper(),
                        mock(ResumeExperienceService.class),
                        candidates);
        assertSame(entity, service.parse(1L));
        verify(mapper).fillMissingContact(1L, "Extracted name", "20000", "extracted@example.test");
        // 候选人归集使用数据库保留的手填信息，而不是模型的不同结果。
        verify(mapper).bindCandidateIfMissing(1L, 2L);
        verify(ai, never()).callForEntity(any(), anyString(), anyString(), any());
        verify(mapper).markParsed(eq(1L), anyString());
    }

    @Test
    void missingOrOversizedContactsDoNotBreakParsing() {
        ResumeMapper mapper = mock(ResumeMapper.class);
        AiChatFacade ai = mock(AiChatFacade.class);
        CandidateService candidates = mock(CandidateService.class);
        ResumeEntity entity = new ResumeEntity();
        entity.setId(1L);
        entity.setCandidateName("");
        entity.setRawText("Synthetic resume");
        when(mapper.claimParse(1L)).thenReturn(1);
        when(mapper.selectById(1L)).thenReturn(entity);
        when(ai.callForEntityWithoutOutputLimit(
                        eq(ModelTier.ECONOMY), anyString(), anyString(), eq(ParsedResume.class)))
                .thenReturn(
                        new ParsedResume(
                                null,
                                "1".repeat(21),
                                " ",
                                null,
                                null,
                                null,
                                List.of(),
                                List.of(),
                                List.of(),
                                List.of()));
        var service =
                new ResumeServiceImpl(
                        mapper,
                        mock(MinioClient.class),
                        ai,
                        mock(ModelRouter.class),
                        new ObjectMapper(),
                        mock(ResumeExperienceService.class),
                        candidates);
        service.parse(1L);
        verify(mapper).fillMissingContact(1L, null, null, null);
        verifyNoInteractions(candidates);
        verify(mapper).markParsed(eq(1L), anyString());
    }

    @Test
    void manualSaveWritesContactsAndParsedJsonWithoutCallingChatModel() throws Exception {
        ResumeMapper mapper = mock(ResumeMapper.class);
        AiChatFacade ai = mock(AiChatFacade.class);
        ResumeEntity entity = new ResumeEntity();
        entity.setId(3L);
        entity.setParseStatus("PARSED");
        entity.setCandidateName("z");
        when(mapper.selectById(3L)).thenReturn(entity);
        ParsedResume parsed =
                new ParsedResume(
                        "Correct name",
                        null,
                        null,
                        null,
                        null,
                        null,
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of());
        var service =
                new ResumeServiceImpl(
                        mapper,
                        mock(MinioClient.class),
                        ai,
                        mock(ModelRouter.class),
                        new ObjectMapper(),
                        mock(ResumeExperienceService.class),
                        mock(CandidateService.class));
        service.updateParsedResume(3L, parsed);
        verify(mapper).updateParsedJson(eq(3L), contains("Correct name"));
        verify(mapper, never()).fillMissingContact(anyLong(), any(), any(), any());
        verifyNoInteractions(ai);
        String sql =
                String.join(
                        " ",
                        ResumeMapper.class
                                .getMethod("updateParsedJson", Long.class, String.class)
                                .getAnnotation(org.apache.ibatis.annotations.Update.class)
                                .value());
        assertTrue(sql.contains("candidate_name ="));
        assertTrue(sql.contains("phone ="));
        assertTrue(sql.contains("email ="));
    }
}
