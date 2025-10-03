package com.example.emailassistant.gemini;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class GeminiService {

    private final RestTemplate restTemplate = new RestTemplate();

    public GeminiService() {
        // Configure RestTemplate so 404 responses do not throw exceptions and can be handled via ResponseEntity
        restTemplate.setErrorHandler(new ResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) throws IOException {
                HttpStatus status = response.getStatusCode();
                // treat server errors and client errors other than 404 as errors
                if (status.series() == HttpStatus.Series.SERVER_ERROR) return true;
                if (status.series() == HttpStatus.Series.CLIENT_ERROR && status != HttpStatus.NOT_FOUND) return true;
                return false;
            }

            @Override
            public void handleError(ClientHttpResponse response) throws IOException {
                // no-op: we'll inspect the ResponseEntity in the caller
            }
        });
    }

    @Value("${gemini.api.key}")
    private String apiKey;

    @Value("${gemini.model}")
    private String model;

    @Value("${gemini.base-url}")
    private String baseUrl;

    public String generateResponseEmail(String incomingEmailText) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("GEMINI_API_KEY is not configured");
        }

        String prompt = "Write a polite, concise email reply to the following:\n\n" + incomingEmailText;

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add("x-goog-api-key", apiKey);

        // First try the generateContent endpoint (some models return structured content)
        String url = baseUrl + "/models/" + model + ":generateContent";

        Map<String, Object> requestBody = new HashMap<>();
        Map<String, Object> part = new HashMap<>();
        part.put("text", prompt);
        Map<String, Object> content = new HashMap<>();
        content.put("parts", List.of(part));
        requestBody.put("contents", List.of(content));

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);

        // Try generateContent with guarded error handling using exchange so we can inspect status
        try {
            ResponseEntity<Map> resp = restTemplate.exchange(url, HttpMethod.POST, entity, Map.class);
            if (resp.getStatusCode().is2xxSuccessful()) {
                Map response = resp.getBody();
                String extracted = extractTextFromResponse(response);
                if (extracted != null && !extracted.isBlank()) return extracted;
            } else if (resp.getStatusCode() == HttpStatus.NOT_FOUND) {
                System.err.println("Gemini generateContent returned 404 (model may not support this method)");
                // fallthrough to try generateText
            } else {
                throw new RuntimeException("Gemini API error (generateContent): " + resp.getStatusCode() + " - " + resp.getBody());
            }
        } catch (HttpClientErrorException e) {
            // Defensive: log and handle 404 without propagating raw exception
            String body = "";
            try { body = e.getResponseBodyAsString(); } catch (Exception ignore) {}
            System.err.println("Gemini generateContent HTTP error: " + e.getStatusCode() + " body=" + body);
            if (e.getStatusCode() != HttpStatus.NOT_FOUND) {
                throw new RuntimeException("Gemini API error (generateContent): " + e.getStatusCode() + " - " + body, e);
            }
            // else fall through
        } catch (RestClientException e) {
            throw new RuntimeException("Gemini API error (generateContent): " + e.getMessage(), e);
        }

        // Fallback: try generateText explicitly
        String url2 = baseUrl + "/models/" + model + ":generateText";
        Map<String, Object> body2 = new HashMap<>();
        Map<String, Object> promptMap = new HashMap<>();
        promptMap.put("text", prompt);
        body2.put("prompt", promptMap);

        HttpEntity<Map<String, Object>> entity2 = new HttpEntity<>(body2, headers);
        try {
            ResponseEntity<Map> resp2 = restTemplate.exchange(url2, HttpMethod.POST, entity2, Map.class);
            if (resp2.getStatusCode().is2xxSuccessful()) {
                Map response2 = resp2.getBody();
                String extracted2 = extractTextFromResponse(response2);
                if (extracted2 != null && !extracted2.isBlank()) return extracted2;
            } else if (resp2.getStatusCode() == HttpStatus.NOT_FOUND) {
                System.err.println("Gemini generateText returned 404 for model " + model);
            } else {
                throw new RuntimeException("Gemini API error (generateText): " + resp2.getStatusCode() + " - " + resp2.getBody());
            }
        } catch (HttpClientErrorException e) {
            String body = "";
            try { body = e.getResponseBodyAsString(); } catch (Exception ignore) {}
            System.err.println("Gemini generateText HTTP error: " + e.getStatusCode() + " body=" + body);
            if (e.getStatusCode() != HttpStatus.NOT_FOUND) {
                throw new RuntimeException("Gemini API error (generateText): " + e.getStatusCode() + " - " + body, e);
            }
        } catch (RestClientException e) {
            throw new RuntimeException("Gemini API error (generateText): " + e.getMessage(), e);
        }

        // If both endpoints failed to produce text, try discovering models and retrying
        String discovered = discoverModelsAndRetry(prompt, headers);
        if (discovered != null && !discovered.isBlank()) return discovered;

        // No useful response
        return "";
    }

    /**
     * Attempt to extract text from several possible response shapes returned by the Generative Language API.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private String extractTextFromResponse(Map response) {
        if (response == null) return null;

        // Top-level 'candidates' array (common)
        Object candidatesObj = response.get("candidates");
        if (candidatesObj instanceof List) {
            List candidates = (List) candidatesObj;
            if (!candidates.isEmpty()) {
                for (Object candObj : candidates) {
                    if (!(candObj instanceof Map)) continue;
                    Map cand = (Map) candObj;
                    // 1) candidate.output (string)
                    Object output = cand.get("output");
                    if (output instanceof String && !((String) output).isBlank()) return (String) output;

                    // 2) candidate.content -> parts -> text
                    Object content = cand.get("content");
                    if (content instanceof Map) {
                        Map contentMap = (Map) content;
                        Object partsObj = contentMap.get("parts");
                        if (partsObj instanceof List) {
                            List parts = (List) partsObj;
                            if (!parts.isEmpty()) {
                                for (Object p : parts) {
                                    if (!(p instanceof Map)) continue;
                                    Map pMap = (Map) p;
                                    Object text = pMap.get("text");
                                    if (text instanceof String && !((String) text).isBlank()) return (String) text;
                                }
                            }
                        }
                        // also try content.text
                        Object ctext = contentMap.get("text");
                        if (ctext instanceof String && !((String) ctext).isBlank()) return (String) ctext;
                    }

                    // 3) candidate.outputText or candidate.text
                    Object outputText = cand.get("outputText");
                    if (outputText instanceof String && !((String) outputText).isBlank()) return (String) outputText;
                    Object text = cand.get("text");
                    if (text instanceof String && !((String) text).isBlank()) return (String) text;
                }
            }
        }

        // 4) top-level 'output' string
        Object outputTop = response.get("output");
        if (outputTop instanceof String && !((String) outputTop).isBlank()) return (String) outputTop;

        // 5) some responses return 'reply' or other shapes — fall back to toString
        return response.toString();
    }

    /**
     * If both generateContent and generateText fail, call ListModels and attempt to pick a suitable model
     * and call generateText with it.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private String discoverModelsAndRetry(String prompt, HttpHeaders headers) {
        try {
            String listUrl = baseUrl + "/models";
            HttpEntity<Void> listEntity = new HttpEntity<>(headers);
            ResponseEntity<Map> resp = restTemplate.exchange(listUrl, HttpMethod.GET, listEntity, Map.class);
            if (!resp.getStatusCode().is2xxSuccessful()) {
                System.err.println("ListModels failed: " + resp.getStatusCode());
                return null;
            }
            Map body = resp.getBody();
            if (body == null) return null;

            Object modelsObj = body.get("models");
            if (!(modelsObj instanceof List)) return null;
            List models = (List) modelsObj;

            // Try to find models with common names and permissions
            for (Object mObj : models) {
                if (!(mObj instanceof Map)) continue;
                Map m = (Map) mObj;
                Object nameObj = m.get("name");
                if (!(nameObj instanceof String)) continue;
                String fullName = (String) nameObj; // e.g. "models/text-bison-001"

                String candidateModel = fullName.startsWith("models/") ? fullName.substring("models/".length()) : fullName;
                // Heuristic: prefer bison/text/gemini ids
                if (candidateModel.toLowerCase().contains("bison") || candidateModel.toLowerCase().contains("text") || candidateModel.toLowerCase().contains("gemini")) {
                    // try generateText with this candidate
                    try {
                        String url = baseUrl + "/models/" + candidateModel + ":generateText";
                        Map<String, Object> body2 = new HashMap<>();
                        Map<String, Object> promptMap = new HashMap<>();
                        promptMap.put("text", prompt);
                        body2.put("prompt", promptMap);

                        HttpEntity<Map<String, Object>> entity2 = new HttpEntity<>(body2, headers);
                        ResponseEntity<Map> resp2 = restTemplate.exchange(url, HttpMethod.POST, entity2, Map.class);
                        if (resp2.getStatusCode().is2xxSuccessful()) {
                            Map response2 = resp2.getBody();
                            String extracted = extractTextFromResponse(response2);
                            if (extracted != null && !extracted.isBlank()) return extracted;
                        }
                    } catch (Exception ignored) {
                        // try next model
                    }
                }
            }

            return null;
        } catch (Exception e) {
            return null;
        }
    }
}
