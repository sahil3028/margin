package dev.margin.repo;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public final class RepositoryDtos {

    private RepositoryDtos() {
    }

    public record CreateRepositoryRequest(
            @NotBlank @Size(min = 3, max = 64)
            @Pattern(regexp = "^[a-z0-9]+(?:-[a-z0-9]+)*$") String slug,
            @NotBlank @Size(max = 200) String title,
            @Size(max = 5000) String description,
            @NotBlank @Size(max = 50000) String taskPrompt,
            @Size(max = 100000) String constraintsMarkdown,
            StudentAiMode studentAiMode) {
    }

    public record AddMemberRequest(
            @NotBlank @jakarta.validation.constraints.Email @Size(max = 320) String email,
            @NotNull RepoRole role) {
        public AddMemberRequest {
            email = email == null ? null : email.trim().toLowerCase(Locale.ROOT);
        }
    }

    public record RepositoryResponse(
            UUID id,
            UUID ownerId,
            String slug,
            String title,
            String description,
            String taskPrompt,
            String constraintsMarkdown,
            StudentAiMode studentAiMode,
            RepoRole role,
            Instant createdAt,
            Instant updatedAt) {
    }

    public record MemberResponse(
            UUID userId,
            String email,
            String displayName,
            RepoRole role,
            Instant joinedAt) {
    }

    /** Mutable only so Jackson can distinguish an omitted PATCH field from an explicit JSON null. */
    public static final class PatchRepositoryRequest {
        private String title;
        private String description;
        private String taskPrompt;
        private String constraintsMarkdown;
        private StudentAiMode studentAiMode;
        private boolean titlePresent;
        private boolean descriptionPresent;
        private boolean taskPromptPresent;
        private boolean constraintsMarkdownPresent;
        private boolean studentAiModePresent;

        public PatchRepositoryRequest() {
        }

        @com.fasterxml.jackson.annotation.JsonSetter("title")
        public void setTitle(String title) {
            this.title = title;
            titlePresent = true;
        }

        @com.fasterxml.jackson.annotation.JsonSetter("description")
        public void setDescription(String description) {
            this.description = description;
            descriptionPresent = true;
        }

        @com.fasterxml.jackson.annotation.JsonSetter("taskPrompt")
        public void setTaskPrompt(String taskPrompt) {
            this.taskPrompt = taskPrompt;
            taskPromptPresent = true;
        }

        @com.fasterxml.jackson.annotation.JsonSetter("constraintsMarkdown")
        public void setConstraintsMarkdown(String constraintsMarkdown) {
            this.constraintsMarkdown = constraintsMarkdown;
            constraintsMarkdownPresent = true;
        }

        @com.fasterxml.jackson.annotation.JsonSetter("studentAiMode")
        public void setStudentAiMode(StudentAiMode studentAiMode) {
            this.studentAiMode = studentAiMode;
            studentAiModePresent = true;
        }

        public String title() { return title; }
        public String description() { return description; }
        public String taskPrompt() { return taskPrompt; }
        public String constraintsMarkdown() { return constraintsMarkdown; }
        public StudentAiMode studentAiMode() { return studentAiMode; }
        public boolean titlePresent() { return titlePresent; }
        public boolean descriptionPresent() { return descriptionPresent; }
        public boolean taskPromptPresent() { return taskPromptPresent; }
        public boolean constraintsMarkdownPresent() { return constraintsMarkdownPresent; }
        public boolean studentAiModePresent() { return studentAiModePresent; }
        public boolean hasChanges() {
            return titlePresent || descriptionPresent || taskPromptPresent
                    || constraintsMarkdownPresent || studentAiModePresent;
        }
    }
}
