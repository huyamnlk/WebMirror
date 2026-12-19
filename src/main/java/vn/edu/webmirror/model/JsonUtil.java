package vn.edu.webmirror.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * Jackson ObjectMapper dùng chung (thread-safe sau khi cấu hình).
 */
public final class JsonUtil {
    public static final ObjectMapper MAPPER = createMapper(false);
    public static final ObjectMapper PRETTY_MAPPER = createMapper(true);

    private JsonUtil() {}

    private static ObjectMapper createMapper(boolean pretty) {
        ObjectMapper m = new ObjectMapper();
        m.registerModule(new JavaTimeModule());
        if (pretty) {
            m.enable(SerializationFeature.INDENT_OUTPUT);
        }
        return m;
    }
}
