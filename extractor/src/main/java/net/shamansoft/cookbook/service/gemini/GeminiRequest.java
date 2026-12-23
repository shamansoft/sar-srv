package net.shamansoft.cookbook.service.gemini;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class GeminiRequest {
    @JsonProperty
    private List<Content> contents;
    @JsonProperty
    private GenerationConfig generationConfig;
    @JsonProperty
    private List<SafetySetting> safetySettings;
    @JsonProperty
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Content systemInstruction;
    /** What the call is for ({@code extract}, {@code feedback}, ...), recorded in its usage event; never sent. */
    @JsonIgnore
    private String purpose;

    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @Data
    public static class Content {
        @JsonProperty
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String role;
        @JsonProperty
        private List<Part> parts;
    }

    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @Data
    public static class Part {
        @JsonProperty
        private String text;
    }

    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @Data
    public static class GenerationConfig {
        @JsonProperty
        private float temperature;
        @JsonProperty
        private double topP;
        @JsonProperty
        private int maxOutputTokens;
        @JsonProperty
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String responseMimeType;
        @JsonProperty
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Object responseSchema;
        @JsonProperty
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private ThinkingConfig thinkingConfig;

        // Debug-tuning-only fields below: unset (null/omitted) unless a debug request
        // explicitly overrides them. Production requests never set these.
        @JsonProperty
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Integer topK;
        @JsonProperty
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Integer seed;
        @JsonProperty
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Float presencePenalty;
        @JsonProperty
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Float frequencyPenalty;
        @JsonProperty
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private List<String> stopSequences;
    }

    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @Data
    public static class ThinkingConfig {
        @JsonProperty
        private int thinkingBudget;
    }

    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @Data
    public static class SafetySetting {
        @JsonProperty
        private String category;
        @JsonProperty
        private String threshold;
    }
}