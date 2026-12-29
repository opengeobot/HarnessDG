package io.harnessdg;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ErrorsWebTest {
    private MockMvc mvc;
    private Catalog catalog;

    @BeforeEach
    void setup() {
        catalog = mock(Catalog.class);
        JdbcTemplate db = mock(JdbcTemplate.class);
        Api api = new Api(catalog, db);
        mvc = MockMvcBuilders.standaloneSetup(api)
                .setControllerAdvice(new Errors())
                .addFilters((ServletRequest req, ServletResponse res, FilterChain chain) -> {
                    req.setAttribute("actor", new Actor("ed", "editor"));
                    chain.doFilter(req, res);
                })
                .build();
    }

    @Test
    void emptyTitleReturns422WithMessage() throws Exception {
        mvc.perform(post("/api/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"team/demo\",\"title\":\"\",\"modality\":\"表格\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("请输入数据集名称"));
    }

    @Test
    void invalidModalityReturns422WithMessage() throws Exception {
        mvc.perform(post("/api/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"team/demo\",\"title\":\"测试\",\"modality\":\"非法\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("请选择数据模态"));
    }

    @Test
    void malformedJsonReturns400WithMessage() throws Exception {
        mvc.perform(post("/api/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").isNotEmpty());
    }

    @Test
    void invalidPathParametersReturn400WithMessage() throws Exception {
        mvc.perform(get("/api/datasets/not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").isNotEmpty());
        mvc.perform(get("/api/versions/1/files/not-a-uuid/content"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").isNotEmpty());
    }

    @Test
    void exceptionHandlersMap404_409_413() throws Exception {
        doThrow(new EmptyResultDataAccessException(1)).when(catalog).create(any(), any());
        mvc.perform(post("/api/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"team/demo\",\"title\":\"测试\",\"modality\":\"表格\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").isNotEmpty());

        doThrow(new DuplicateKeyException("dup")).when(catalog).create(any(), any());
        mvc.perform(post("/api/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"team/demo\",\"title\":\"测试\",\"modality\":\"表格\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").isNotEmpty());

        doThrow(new MaxUploadSizeExceededException(64L * 1024 * 1024)).when(catalog).create(any(), any());
        mvc.perform(post("/api/datasets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"team/demo\",\"title\":\"测试\",\"modality\":\"表格\"}"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.message").isNotEmpty());
    }
}
