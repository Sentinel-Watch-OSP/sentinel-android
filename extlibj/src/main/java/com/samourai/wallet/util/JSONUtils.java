package com.samourai.wallet.util;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

public class JSONUtils {
    /**
     * #575: Jackson's defaults allow 1000 nested levels and documents of
     * any length. Library documents are a few levels deep; cap nesting at
     * 64 and length at the backup envelope size so a crafted reply fails
     * as a parse error instead of recursing or exhausting the heap.
     */
    static final int MAX_NESTING_DEPTH = 64;
    static final long MAX_DOCUMENT_LENGTH = StrictJsonScreen.BACKUP_MAX_CHARS;

    private static JSONUtils instance;

    private ObjectMapper objectMapper;

    public static final JSONUtils getInstance() {
        if (instance == null) {
            instance = new JSONUtils();
        }
        return instance;
    }

    public JSONUtils() {
        JsonFactory factory = JsonFactory.builder()
                .streamReadConstraints(StreamReadConstraints.builder()
                        .maxNestingDepth(MAX_NESTING_DEPTH)
                        .maxDocumentLength(MAX_DOCUMENT_LENGTH)
                        .build())
                .build();
        objectMapper = new ObjectMapper(factory);
        objectMapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        objectMapper.disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
    }

    public ObjectMapper getObjectMapper() {
        return objectMapper;
    }
}
