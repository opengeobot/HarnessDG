package io.harnessdg.ai;

import io.harnessdg.ai.service.MasterDataModelService;
import io.harnessdg.common.exception.ApiError;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MasterDataModelTest {

    @Test
    void validateAttributesEnforcesKeyAndAliases() {
        var cleaned = MasterDataModelService.validateAttributes(List.of(
                Map.of("name", "subject_id", "label", "受试者ID", "data_type", "string",
                        "is_key", true, "aliases", "participant_id, patient_id"),
                Map.of("name", "age", "label", "年龄", "data_type", "integer", "required", false)
        ), "subject_id");
        assertEquals(2, cleaned.size());
        assertEquals(true, cleaned.get(0).get("is_key"));
        assertEquals(true, cleaned.get(0).get("required"));
        assertEquals(List.of("participant_id", "patient_id"), cleaned.get(0).get("aliases"));

        assertThrows(ApiError.class, () -> MasterDataModelService.validateAttributes(
                List.of(Map.of("name", "age", "label", "年龄", "data_type", "integer")), "subject_id"));
        assertThrows(ApiError.class, () -> MasterDataModelService.validateAttributes(
                List.of(Map.of("name", "subject_id", "data_type", "unknown_type")), "subject_id"));
    }
}
