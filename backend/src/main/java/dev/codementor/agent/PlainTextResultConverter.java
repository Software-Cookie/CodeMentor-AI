package dev.codementor.agent;

import java.lang.reflect.Type;
import org.springframework.ai.tool.execution.DefaultToolCallResultConverter;
import org.springframework.ai.tool.execution.ToolCallResultConverter;

// Returns String tool results verbatim. Spring AI's default converter JSON-encodes them ("line1\nline2" with quotes
// and escapes), which is harder for models and humans to read and wastes tokens on escape characters.
// Non-String results still go through the default JSON conversion.
public class PlainTextResultConverter implements ToolCallResultConverter {

    private final ToolCallResultConverter fallback = new DefaultToolCallResultConverter();

    // Passes strings through unchanged.
    @Override
    public String convert(Object result, Type returnType) {
        if (result instanceof String s) {
            return s;
        }
        return fallback.convert(result, returnType);
    }
}
