package org.agent.services;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record OpenAiApiResponse(List<OutputItem> output) {
    public String outputText() {
        StringBuilder text = new StringBuilder();
        if (output != null) {
            for (OutputItem item : output) {
                if (item == null || item.content() == null) {
                    continue;
                }
                for (ContentItem content : item.content()) {
                    if (content != null
                            && "output_text".equals(content.type())
                            && content.text() != null) {
                        text.append(content.text());
                    }
                }
            }
        }

        if (text.length() == 0) {
            throw new IllegalStateException("OpenAI response contained no output text");
        }
        return text.toString();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OutputItem(String type, List<ContentItem> content) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ContentItem(String type, String text) {}
}
