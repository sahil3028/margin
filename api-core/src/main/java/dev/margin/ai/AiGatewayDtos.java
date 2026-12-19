package dev.margin.ai;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public final class AiGatewayDtos {

    private AiGatewayDtos() {
    }

    public record MentorReviewRequest(
            @NotBlank @Size(max = 4000) String prompt,
            Boolean includeImages,
            Boolean saveDraft) {
        public MentorReviewRequest {
            includeImages = includeImages == null ? Boolean.TRUE : includeImages;
            saveDraft = saveDraft == null ? Boolean.FALSE : saveDraft;
        }
    }

    public record StudentHelperRequest(
            @NotBlank @Size(max = 4000) String question,
            Boolean persistReply) {
        public StudentHelperRequest {
            persistReply = persistReply == null ? Boolean.FALSE : persistReply;
        }
    }

    public record RagSearchRequest(
            @NotBlank @Size(max = 2000) String query,
            @Pattern(regexp = "hybrid|vector_only") String searchStrategy,
            Integer topK) {
    }
}
