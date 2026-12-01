package com.insightfinder.mapper;

import static com.insightfinder.util.ParseUtil.fromMicroSecondToMillis;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import com.insightfinder.config.Config;
import com.insightfinder.config.model.PromptConfig;
import com.insightfinder.config.model.SplitSpanPromptConfig;
import com.insightfinder.config.model.ValueMapping;
import com.insightfinder.model.SpanOverwrite;
import com.insightfinder.model.message.TraceInfo;
import com.insightfinder.model.request.ContentData;
import com.insightfinder.model.request.InputPrompt;
import com.insightfinder.model.request.ResponseRecord;
import com.insightfinder.model.request.SpanDataBody;
import com.insightfinder.model.request.SpanDataBody.SpanDataBodyBuilder;
import com.insightfinder.model.request.SpanNode;
import com.insightfinder.model.request.TraceDataBody;
import com.insightfinder.service.SensitiveDataFilter;
import com.insightfinder.util.ParseUtil;
import com.insightfinder.util.TokenizerUtil;
import io.opentelemetry.api.internal.StringUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class TraceDataMapper {

  private static TraceDataMapper instance;
  /** Where the trace type is read from when data.attrMapping has no trace_type. */
  static final ValueMapping DEFAULT_TRACE_TYPE = new ValueMapping(List.of("tags.type"));
  private static final Map<String, ValueMapping> valueMappings = Config.getInstance()
      .getAttrMapping();
  private static final Config config = Config.getInstance();
  private static final String LLM_JUDGE_URI = "/llm-as-judge/";

  private TraceDataMapper() {
  }

  public static TraceDataMapper getInstance() {
    if (instance == null) {
      instance = new TraceDataMapper();
    }
    return instance;
  }

  public com.insightfinder.mapper.TraceInfo fromRawJaegerData(JSONObject rawJaegerData,
      TraceInfo traceInfo) {
    try {
      if (rawJaegerData == null || rawJaegerData.isEmpty()) {
        log.info("Empty Jaeger raw data. Unable to extract prompt / response data.");
        return null;
      }
      var traceDataBody = new TraceDataBody();
      var rawData = rawJaegerData.getJSONArray("data");
      if (rawData == null || rawData.isEmpty()) {
        return null;
      }
      var rawTrace = rawData.getJSONObject(0);
      var rawSpans = rawTrace.getJSONArray("spans");
      Map<String, ContentData> promptPairs = new HashMap<>();
      String entryOperation = rawSpans.stream()
          .min(Comparator.comparing(o -> ((JSONObject) o).getLong("startTime")))
          .map(o -> ((JSONObject) o).getString("operationName").trim()).orElse(null);
      if (!StringUtils.isNullOrEmpty(entryOperation) && entryOperation.contains(LLM_JUDGE_URI)) {
        return null;
      }
      String username = null;
      String overwriteTraceId = null;
      SpanOverwrite spanOverwrite = null;
      String sessionId = null;
      String traceType = null;  // the root span's (earliest start) "type" attribute
      long rootStart = Long.MAX_VALUE;
      List<SplitSpanMessage> splitSpanMessages = new ArrayList<>();
      for (int i = 0; i < rawSpans.size(); i++) {
        var curSpan = rawSpans.getJSONObject(i);

        // Set some properties based on first and last span
        if (i == 0) {
          long startTime = fromMicroSecondToMillis(curSpan.getLong("startTime"));
          traceDataBody.setStartTime(startTime);
        }
        if (i == rawSpans.size() - 1) {
          long endTime = fromMicroSecondToMillis(
              curSpan.getLong("startTime") + curSpan.getLong("duration"));
          traceDataBody.setEndTime(endTime);
          traceDataBody.setDuration(traceDataBody.getEndTime() - traceDataBody.getStartTime());
        }

        SpanInfo spanInfo = getSpanDataBody(curSpan);
        if (spanInfo != null) {
          var spanDataBody = spanInfo.getSpanDataBody();
          if (!StringUtils.isNullOrEmpty(spanInfo.getOverwriteTraceId())) {
            overwriteTraceId = spanInfo.getOverwriteTraceId();
            spanOverwrite = SpanOverwrite.builder()
                .originalSpanId(spanDataBody.getSpanID())
                .overwriteSpanId(spanDataBody.getOverwriteSpanId())
                .build();
          }
          if (spanDataBody != null) {
            traceDataBody.addSpan(spanDataBody);
            String spanUsername = spanInfo.getUsername();
            if (!StringUtils.isNullOrEmpty(spanUsername)) {
              if (StringUtils.isNullOrEmpty(username)) {
                username = spanUsername;
              }
            }
            if (StringUtils.isNullOrEmpty(sessionId)) {
              sessionId = spanInfo.getSessionId();
            }
            if (spanDataBody.getStartTime() < rootStart) {
              rootStart = spanDataBody.getStartTime();
              traceType = spanInfo.getTraceType();
            }
            if (spanInfo.getSplitSpanMessage() != null) {
              splitSpanMessages.add(spanInfo.getSplitSpanMessage());
            }
            var promptPair = spanInfo.getContentData();
            if (promptPair != null && !promptPair.isEmpty()) {
              var key = promptPair.getPromptHash();
              if (key != null) {
                if (promptPairs.containsKey(key)) {
                  var existingPromptPair = promptPairs.get(key);
                  var existingPromptDuration = existingPromptPair.getInputPrompt().getDuration();
                  var newPromptDuration = promptPair.getInputPrompt().getDuration();
                  if (newPromptDuration > existingPromptDuration) {
                    promptPairs.put(key, promptPair);
                  }
                } else {
                  promptPairs.put(key, promptPair);
                }
              }
            }
          }
        }
      }
      // Prompt and response on different spans (e.g. one span per chat message)
      for (ContentData splitPair : SplitSpanPromptPairer.pair(splitSpanMessages,
          getSplitSpanConfig())) {
        var key = splitPair.getPromptHash();
        if (key == null) {
          continue;
        }
        var existingPromptPair = promptPairs.get(key);
        if (existingPromptPair == null || splitPair.getInputPrompt().getDuration()
            > existingPromptPair.getInputPrompt().getDuration()) {
          promptPairs.put(key, splitPair);
        }
      }

      String traceId =
          StringUtils.isNullOrEmpty(overwriteTraceId) ? traceInfo.getTraceId() : overwriteTraceId;
      var processes = rawTrace.getJSONObject("processes");
      traceDataBody.setProcesses(processes);
      traceDataBody.setInstanceName(processes.getJSONObject("p1").getString("serviceName"));
      traceDataBody.setTraceID(traceId);
      traceDataBody.setUsername(username);

      // AW-2536: before composeSpanRelations, which may rename span ids the fallback walks
      traceDataBody.applyOnCallPartialTokenTotal();
      traceDataBody.composeSpanRelations(spanOverwrite);

      for (ContentData promptContentData : promptPairs.values()) {
        promptContentData.overWriteSpanId(spanOverwrite);
        promptContentData.setTraceId(traceId);
        promptContentData.setInstanceName(traceDataBody.getInstanceName());
        promptContentData.setUsername(traceDataBody.getUsername());
        promptContentData.setEntryOperation(entryOperation);
        promptContentData.setSessionId(sessionId);
        promptContentData.setTraceType(traceType);
        promptContentData.setTraceStartTimestamp(traceDataBody.getStartTime());
      }

      return com.insightfinder.mapper.TraceInfo.builder()
          .promptResponsePairs(promptPairs.values().stream().toList())
          .traceDataBody(traceDataBody)
          .spanTree(buildSpanTree(traceDataBody))
          .build();
    } catch (Exception e) {
      log.error("Error mapping Jaeger raw data to IF trace: {}", e.getMessage());
      return null;
    }
  }

  private SpanInfo getSpanDataBody(JSONObject rawSpanData) {
    if (rawSpanData == null || rawSpanData.isEmpty()) {
      return null;
    }

    var rawAttributes = rawSpanData.getJSONArray("tags");
    var attributes = ParseUtil.getAttrMapFromJsonArray(rawAttributes);

    if (attributes.containsKey("chat.prompt_tokens") || attributes.containsKey("prompt_tokens")) {
      Object rawPromptTokens = attributes.get("prompt_tokens");
      Object rawChatPromptTokens = attributes.get("chat.prompt_tokens");
      log.info(
          "[TokenDebugOtelTrace] getSpanDataBody operationName={} useCustomTokenizer={} "
              + "prompt_tokens={} (type={}) chat.prompt_tokens={} (type={})",
          rawSpanData.getString("operationName"), config.useCustomTokenizer(),
          rawPromptTokens, rawPromptTokens == null ? "null" : rawPromptTokens.getClass().getName(),
          rawChatPromptTokens, rawChatPromptTokens == null ? "null" : rawChatPromptTokens.getClass().getName());
    }

    // Remove sensitive attributes
    removeSensitiveAttributes(attributes);

    var spanDataBodyBuilder = SpanDataBody.builder()
        .spanID(rawSpanData.getString("spanID"))
        .traceID(rawSpanData.getString("traceID"))
        .operationName(rawSpanData.getString("operationName"))
        .processID(rawSpanData.getString("processID"))
        .startTime(fromMicroSecondToMillis(rawSpanData.getLong("startTime")))
        .duration(fromMicroSecondToMillis(rawSpanData.getLong("duration")))
        .attributes(attributes);

    try {
      var spanError = rawSpanData.get("error");
      var attrError = attributes.get("error");
      if (spanError != null || attrError != null) {
        var error = spanError != null ? spanError : attrError;
        if (error instanceof String errorStr) {
          if (errorStr.equalsIgnoreCase("true")) {
            spanDataBodyBuilder.error(true);
          } else if (errorStr.equalsIgnoreCase("false")) {
            spanDataBodyBuilder.error(false);
          } else {
            spanDataBodyBuilder.error(!errorStr.isEmpty());
          }
        } else if (error instanceof Boolean) {
          spanDataBodyBuilder.error((Boolean) error);
        } else {
          log.info("unsupported span error type: {}", error.getClass().getName());
          spanDataBodyBuilder.error(false);
        }
      } else {
        extractErrorFlag(attributes, spanDataBodyBuilder);
      }
    } catch (Exception e) {
      log.error("Error parsing error messages: {}, span: {}", e.getMessage(), rawSpanData);
      spanDataBodyBuilder.error(false);
    }

    try {
      var promptResponseValueMapping = valueMappings.get("prompt_response");
      var prompt = ParseUtil.getValueInAttrByPath(promptResponseValueMapping, attributes);
      if (prompt != null) {
        attributes.put("prompt_response", prompt);
      }
    } catch (Exception e) {
      log.error("Error parsing prompt_response: {}", e.getMessage());
    }

    String username = null;
    try {
      username = extractUsername(attributes);
    } catch (Exception e) {
      log.error("Error parsing username: {}", e.getMessage());
    }

    String sessionId = null;
    try {
      sessionId = extractSessionId(attributes);
    } catch (Exception e) {
      log.error("Error parsing sessionId: {}", e.getMessage());
    }

    String traceType = null;
    try {
      traceType = extractTraceType(attributes);
    } catch (Exception e) {
      log.error("Error parsing trace type: {}", e.getMessage());
    }

    try {
      if (!config.useCustomTokenizer()) {
        extractTokens(attributes);
      }
    } catch (Exception e) {
      log.error("Error parsing total_tokens: {}", e.getMessage());
    }

    ContentData contentData = null;
    try {
      contentData = extractPromptPair(attributes);
    } catch (Exception e) {
      log.error("Error parsing prompt: {}", e.getMessage());
    }

    try {
      extractUnsuccessfulResponseFlag(attributes);
    } catch (Exception e) {
      log.error("Error parsing unsuccessful_response: {}", e.getMessage());
    }

    try {
      if (config.overwriteTimestamp()) {
        Long overwriteTimestamp = getOverwriteTimestamp(attributes);
        if (overwriteTimestamp != null) {
          spanDataBodyBuilder.startTime(overwriteTimestamp);
        }
      }
    } catch (Exception e) {
      log.error("Error parsing overwrite_timestamp: {}", e.getMessage());
    }

    String overwriteTraceId = null;
    try {
      if (config.overwriteTraceAndSpanIdByUUID()) {
        String uuid = getOverwriteTraceAndSpanId(attributes);
        if (uuid != null) {
          overwriteTraceId = uuid;
          spanDataBodyBuilder.overwriteSpanId(uuid);
        }
      }
    } catch (Exception e) {
      log.error("Error parsing overwrite_traceId: {}", e.getMessage());
    }

    var references = rawSpanData.getJSONArray("references");
    if (!references.isEmpty()) {
      var reference = references.getJSONObject(0);
      if (reference.getString("refType").equals("CHILD_OF")) {
        spanDataBodyBuilder.parentSpanId(reference.getString("spanID"));
      } else {
        spanDataBodyBuilder.parentSpanId("");
      }
    }

    SpanDataBody spanDataBody = spanDataBodyBuilder.build();

    SplitSpanMessage splitSpanMessage = null;
    try {
      splitSpanMessage = SplitSpanPromptPairer.fromSpan(getSplitSpanConfig(), attributes,
          spanDataBody.getSpanID(), spanDataBody.getStartTime(), spanDataBody.getDuration(),
          parseTokenCount(attributes.get("prompt_tokens")),
          parseTokenCount(attributes.get("response_tokens")));
    } catch (Exception e) {
      log.error("Error parsing split-span prompt/response: {}", e.getMessage());
    }

    if (contentData != null) {
      contentData.setSpanId(spanDataBody.getSpanID());
      contentData.setDuration(spanDataBody.getDuration());
      contentData.setStartTime(spanDataBody.getStartTime());
      contentData.setSessionId(sessionId);
    }
    SpanInfo.SpanInfoBuilder spanInfoBuilder = SpanInfo.builder()
        .spanDataBody(spanDataBody)
        .overwriteTraceId(overwriteTraceId)
        .contentData(contentData)
        .sessionId(sessionId)
        .traceType(traceType)
        .username(username)
        .splitSpanMessage(splitSpanMessage);
    return spanInfoBuilder.build();
  }

  private SplitSpanPromptConfig getSplitSpanConfig() {
    var promptExtractionConfig = config.getPromptExtraction();
    return promptExtractionConfig == null ? null : promptExtractionConfig.getSplitSpan();
  }

  private void extractTokens(Map<String, Object> attributes) {
    var promptTokenMapping = valueMappings.get("prompt_token");
    var responseTokenMapping = valueMappings.get("response_token");
    Integer totalTokens = null;
    Integer promptTokens = null;
    Integer responseTokens = null;
    if (promptTokenMapping != null) {
      var promptToken = ParseUtil.getValueInAttrByPath(promptTokenMapping, attributes);
      if (promptToken != null) {
        totalTokens = 0;
        if (promptToken instanceof String) {
          promptTokens = Integer.parseInt((String) promptToken);
        } else if (promptToken instanceof Integer) {
          promptTokens = (Integer) promptToken;
        }
        totalTokens += promptTokens;
      }
    }
    if (responseTokenMapping != null) {
      var responseToken = ParseUtil.getValueInAttrByPath(responseTokenMapping, attributes);
      if (responseToken != null) {
        if (totalTokens == null) {
          totalTokens = 0;
        }
        if (responseToken instanceof String) {
          responseTokens = Integer.parseInt((String) responseToken);
        } else if (responseToken instanceof Integer) {
          responseTokens = (Integer) responseToken;
        }
        totalTokens += responseTokens;
      }
    }
    Object existingPromptTokens = attributes.get("prompt_tokens");
    Object existingResponseTokens = attributes.get("response_tokens");
    Object existingTotalTokens = attributes.get("total_tokens");
    log.info(
        "[TokenDebugOtelTrace] extractTokens BEFORE existingPromptTokens={} existingResponseTokens={} "
            + "existingTotalTokens={} computedPromptTokens={} computedResponseTokens={} computedTotalTokens={}",
        existingPromptTokens, existingResponseTokens, existingTotalTokens, promptTokens, responseTokens,
        totalTokens);
    boolean promptTokensAlreadyValid =
        existingPromptTokens != null && !Integer.valueOf(0).equals(existingPromptTokens);
    boolean responseTokensAlreadyValid =
        existingResponseTokens != null && !Integer.valueOf(0).equals(existingResponseTokens);
    boolean totalTokensAlreadyValid =
        existingTotalTokens != null && !Integer.valueOf(0).equals(existingTotalTokens);
    if (totalTokens != null && !totalTokensAlreadyValid) {
      attributes.put("total_tokens", totalTokens);
    }
    if (promptTokens != null && !promptTokensAlreadyValid) {
      attributes.put("prompt_tokens", promptTokens);
    }
    if (responseTokens != null && !responseTokensAlreadyValid) {
      attributes.put("response_tokens", responseTokens);
    }
    log.info("[TokenDebugOtelTrace] extractTokens AFTER prompt_tokens={} response_tokens={} total_tokens={}",
        attributes.get("prompt_tokens"), attributes.get("response_tokens"), attributes.get("total_tokens"));
  }

  private void extractErrorFlag(Map<String, Object> attributes,
      SpanDataBodyBuilder spanDataBodyBuilder) {
    var errorFieldValeMapping = valueMappings.get("error");
    if (errorFieldValeMapping == null) {
      log.info("No error message path provided");
      spanDataBodyBuilder.error(false);
      return;
    }
    var error = ParseUtil.getValueInAttrByPath(errorFieldValeMapping, attributes);
    if (error != null) {
      if (error instanceof String errorMessages) {
        try {
          var errorMessage = JSON.parse(errorMessages);
          if (errorMessage instanceof JSONObject errorMessageObj) {
            spanDataBodyBuilder.error(!errorMessageObj.isEmpty());
          } else if (errorMessage instanceof JSONArray errorMessageList) {
            spanDataBodyBuilder.error(!errorMessageList.isEmpty());
          } else {
            log.info("unsupported span attribute error type: {}", error);
            spanDataBodyBuilder.error(false);
          }
        } catch (JSONException e) {
          var hasErrorMessage = StringUtils.isNullOrEmpty(errorMessages);
          spanDataBodyBuilder.error(hasErrorMessage);
        }
      } else if (error instanceof Boolean) {
        spanDataBodyBuilder.error((Boolean) error);
      } else {
        log.info("unsupported span attribute error type: {}", error.getClass().getName());
        spanDataBodyBuilder.error(false);
      }
    } else {
      spanDataBodyBuilder.error(false);
    }
  }

  private String extractUsername(Map<String, Object> attributes) {
    var usernameFieldValeMapping = valueMappings.get("username");
    if (usernameFieldValeMapping == null) {
      log.info("No username message path provided");
      return null;
    }
    var username = ParseUtil.getValueInAttrByPath(usernameFieldValeMapping, attributes);
    if (username == null) {
      return null;
    } else {
      return (String) username;
    }
  }

  private String extractSessionId(Map<String, Object> attributes) {
    var sessionIdValueMapping = valueMappings.get("session_id");
    if (sessionIdValueMapping == null) {
      log.info("No sessionId message path provided");
      return null;
    }
    var sessionId = ParseUtil.getValueInAttrByPath(sessionIdValueMapping, attributes);
    if (sessionId == null) {
      return null;
    } else {
      return (String) sessionId;
    }
  }

  /**
   * The span's trace type, e.g. "news" (optional: null when the span has none). Read from
   * data.attrMapping.trace_type when configured, else from the span attribute "type".
   */
  private String extractTraceType(Map<String, Object> attributes) {
    var traceTypeValueMapping = valueMappings.get("trace_type");
    var traceType = ParseUtil.getValueInAttrByPath(
        traceTypeValueMapping != null ? traceTypeValueMapping : DEFAULT_TRACE_TYPE, attributes);
    if (traceType == null) {
      return null;
    }
    String value = String.valueOf(traceType).trim();
    return value.isEmpty() ? null : value;
  }

  private ContentData extractPromptPair(Map<String, Object> attributes) {
    var promptExtractionConfig = Config.getInstance().getPromptExtraction();
    var processPath = promptExtractionConfig.getProcessPath();
    var processNames = promptExtractionConfig.getProcessNames();
    var process = (String) ParseUtil.getValueInAttrByPath(processPath, attributes);
    if (process == null || !processNames.contains(process)) {
      log.warn("Process mapping failed for process.");
      return null;
    }
    var inputPromptMapping = promptExtractionConfig.getPromptConfig().get("input_prompt");
    var outputPromptMapping = promptExtractionConfig.getPromptConfig().get("output_prompt");
    var inputPrompt = extractPrompt(inputPromptMapping, attributes);
    var outputPrompt = extractPrompt(outputPromptMapping, attributes);
    if (!StringUtils.isNullOrEmpty(inputPrompt) && !StringUtils.isNullOrEmpty(outputPrompt)) {
      log.info(
          "[TokenDebugOtelTrace] extractPromptPair BEFORE prompt_tokens={} response_tokens={} "
              + "total_tokens={} useCustomTokenizer={}",
          attributes.get("prompt_tokens"), attributes.get("response_tokens"), attributes.get("total_tokens"),
          config.useCustomTokenizer());
      if (config.useCustomTokenizer()) {
        Object existingPromptTokens = attributes.get("prompt_tokens");
        if (existingPromptTokens == null || Integer.valueOf(0).equals(existingPromptTokens)) {
          attributes.put("prompt_tokens", TokenizerUtil.splitByWhiteSpaceTokenizer(inputPrompt));
        }
        Object existingResponseTokens = attributes.get("response_tokens");
        if (existingResponseTokens == null || Integer.valueOf(0).equals(existingResponseTokens)) {
          attributes.put("response_tokens", TokenizerUtil.splitByWhiteSpaceTokenizer(outputPrompt));
        }
        Object existingTotalTokens = attributes.get("total_tokens");
        if (existingTotalTokens == null || Integer.valueOf(0).equals(existingTotalTokens)) {
          Integer promptTokensForTotal = parseTokenCount(attributes.get("prompt_tokens"));
          Integer responseTokensForTotal = parseTokenCount(attributes.get("response_tokens"));
          attributes.put("total_tokens",
              (promptTokensForTotal == null ? 0 : promptTokensForTotal)
                  + (responseTokensForTotal == null ? 0 : responseTokensForTotal));
        }
      }
      Integer parsedPromptTokens = parseTokenCount(attributes.get("prompt_tokens"));
      int promptTokens = parsedPromptTokens != null ? parsedPromptTokens
          : TokenizerUtil.splitByWhiteSpaceTokenizer(inputPrompt);
      Integer parsedResponseTokens = parseTokenCount(attributes.get("response_tokens"));
      int responseTokens = parsedResponseTokens != null ? parsedResponseTokens
          : TokenizerUtil.splitByWhiteSpaceTokenizer(outputPrompt);
      log.info(
          "[TokenDebugOtelTrace] extractPromptPair AFTER prompt_tokens={} response_tokens={} total_tokens={}",
          attributes.get("prompt_tokens"), attributes.get("response_tokens"), attributes.get("total_tokens"));
      return ContentData.builder()
          .inputPrompt(new InputPrompt(inputPrompt, promptTokens))
          .responseRecord(new ResponseRecord(outputPrompt, responseTokens))
          .build();
    } else {
      return null;
    }
  }

  private Integer parseTokenCount(Object rawValue) {
    if (rawValue instanceof String) {
      return Integer.parseInt((String) rawValue);
    } else if (rawValue instanceof Integer) {
      return (Integer) rawValue;
    }
    return null;
  }

  private String extractPrompt(PromptConfig promptConfig, Map<String, Object> attributes) {
    if (promptConfig == null) {
      return null;
    }
    var promptPath = promptConfig.getFieldPath();
    if (StringUtils.isNullOrEmpty(promptPath)) {
      return null;
    }
    var inputPromptValue = ParseUtil.getValueInAttrByPath(promptPath, attributes);
    if (!(inputPromptValue instanceof String)) {
      return null;
    }
    if (!StringUtils.isNullOrEmpty(promptConfig.getValuePath())) {
      try {
        var promptJson = JSONObject.parse((String) inputPromptValue);
        return promptJson.getString(promptConfig.getValuePath());
      } catch (Exception e) {
        log.debug("Error parsing prompt JSON {}: {}", inputPromptValue, e.getMessage());
        return null;
      }
    } else {
      return (String) inputPromptValue;
    }
  }

  private void removeSensitiveAttributes(Map<String, Object> attributes) {
    attributes.remove("x-licensekey");
    attributes.remove("x-trace-project");
  }


  private void extractUnsuccessfulResponseFlag(Map<String, Object> attributes) {
    var unsuccessResponseExtractionConfig = Config.getInstance()
        .getUnsuccessResponseExtractionConfig();
    var processPath = unsuccessResponseExtractionConfig.getProcessPath();
    var processNames = unsuccessResponseExtractionConfig.getProcessNames();
    var process = (String) ParseUtil.getValueInAttrByPath(processPath, attributes);
    if (process == null || !processNames.contains(process)) {
      return;
    }
    var config = unsuccessResponseExtractionConfig.getConfig();
    if (config == null) {
      return;
    }
    var pathConfig = config.get("output_prompt");
    String path = pathConfig.getFieldPath();
    if (ParseUtil.pathExistInAttr(path, attributes)) {
      var responseValue = ParseUtil.getValueInAttrByPath(path, attributes);
      if (responseValue instanceof String response) {
        attributes.put("unsuccessful_response",
            StringUtils.isNullOrEmpty(response) || response.equals("\"\""));
      }
    }
  }

  private Long getOverwriteTimestamp(Map<String, Object> attributes) {
    var overwriteTimestampPath = config.getOverwriteTimestampPath();
    if (StringUtils.isNullOrEmpty(overwriteTimestampPath)) {
      return null;
    }
    var timestamp = ParseUtil.getValueInAttrByPath(overwriteTimestampPath, attributes);
    if (timestamp == null) {
      return null;
    }
    return Long.parseLong(timestamp.toString());
  }

  private String getOverwriteTraceAndSpanId(Map<String, Object> attributes) {
    var overwriteUUIDPath = config.getOverwriteUUIDPath();
    if (StringUtils.isNullOrEmpty(overwriteUUIDPath)) {
      return null;
    }
    var uuid = ParseUtil.getValueInAttrByPath(overwriteUUIDPath, attributes);
    if (uuid == null) {
      return null;
    }
    return (String) uuid;
  }

  private SpanNode buildSpanTree(TraceDataBody traceDataBody) {
    return traceDataBody.getSpans().values().stream()
        .findFirst()
        .map(this::toSpanNode)
        .orElse(null);
  }

  private SpanNode toSpanNode(SpanDataBody span) {
    List<SpanNode> children = span.getChildSpans().values().stream()
        .map(this::toSpanNode)
        .collect(Collectors.toList());
    return SpanNode.builder()
        .spanId(span.getSpanID())
        .operationName(span.getOperationName())
        .children(children.isEmpty() ? null : children)
        .build();
  }
}
