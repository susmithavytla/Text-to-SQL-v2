package com.example.texttosql.ai;

import java.net.URI;
import java.net.http.HttpRequest;

/** Only the model segment can change. Both endpoints use the same Gemini developer API. */
record GeminiFallback(URI primary, URI secondary) {
    static GeminiFallback configure(String primary, String secondary) {
        if (secondary.isBlank()) return null;
        if (primary.equalsIgnoreCase(secondary))
            throw new IllegalArgumentException("Gemini fallback must differ from MODEL_NAME.");
        return new GeminiFallback(endpoint(primary), endpoint(secondary));
    }

    private static URI endpoint(String model) {
        if (!model.matches("gemini-[A-Za-z0-9][A-Za-z0-9._-]{0,151}") || model.contains(".."))
            throw new IllegalArgumentException("Expected a Gemini model ID without a URL or path.");
        return URI.create("https://generativelanguage.googleapis.com/v1beta/models/"
                + model + ":generateContent");
    }

    HttpRequest retry(HttpRequest request) {
        if (!primary.equals(request.uri()) || !"POST".equals(request.method()))
            throw new IllegalStateException("Unexpected Gemini request.");
        // NativeProvider uses a repeatable byte-array publisher for the scoped prompt.
        return HttpRequest.newBuilder(request, (name, value) -> true).uri(secondary).build();
    }
}
