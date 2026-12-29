package io.harnessdg.dataset;

import io.harnessdg.common.exception.GlobalExceptionHandler;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.web.RequestIdFilter;
import io.harnessdg.dataset.controller.DatasetController;
import io.harnessdg.dataset.service.DatasetService;
import jakarta.servlet.*;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ErrorsWebTest {
    private MockMvc mvc;
    private DatasetService datasets;

    @BeforeEach
    void setup() {
        datasets = mock(DatasetService.class);
        DatasetController ctrl = new DatasetController(datasets);
        mvc = MockMvcBuilders.standaloneSetup(ctrl)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters((ServletRequest req, ServletResponse res, FilterChain chain) -> {
                    req.setAttribute(RequestIdFilter.ATTR, "req-test-1234");
                    req.setAttribute(Principal.ATTR, new Principal(1L, "ed", "编辑", false, "WEB", UUID.randomUUID(), "csrf", null));
                    chain.doFilter(req, res);
                })
                .build();
    }

    @Test
    void validationErrorReturnsV2Envelope() throws Exception {
        mvc.perform(post("/api/v2/workspaces/1/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"team/demo\",\"title\":\"\",\"modality\":\"表格\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("请输入数据集名称"))
                .andExpect(jsonPath("$.request_id").value("req-test-1234"))
                .andExpect(jsonPath("$.retryable").value(false));
    }

    @Test
    void malformedJsonAndBadParamReturn400Envelope() throws Exception {
        mvc.perform(post("/api/v2/workspaces/1/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.request_id").value("req-test-1234"));

        mvc.perform(get("/api/v2/workspaces/1/datasets/not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void exceptionHandlersMap404_409_413() throws Exception {
        doThrow(new EmptyResultDataAccessException(1)).when(datasets).createDataset(any(), anyLong(), any(), any(), any(), any(), any());
        mvc.perform(post("/api/v2/workspaces/1/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"team/demo\",\"title\":\"测试\",\"modality\":\"表格\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        doThrow(new DuplicateKeyException("dup")).when(datasets).createDataset(any(), anyLong(), any(), any(), any(), any(), any());
        mvc.perform(post("/api/v2/workspaces/1/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"team/demo\",\"title\":\"测试\",\"modality\":\"表格\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        doThrow(new MaxUploadSizeExceededException(68L * 1024 * 1024)).when(datasets).createDataset(any(), anyLong(), any(), any(), any(), any(), any());
        mvc.perform(post("/api/v2/workspaces/1/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"team/demo\",\"title\":\"测试\",\"modality\":\"表格\"}"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("PAYLOAD_TOO_LARGE"));
    }
}
