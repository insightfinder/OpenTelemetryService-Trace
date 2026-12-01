package com.insightfinder.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.insightfinder.model.request.SpanDataBody;
import org.junit.jupiter.api.Test;

/**
 * Each span keeps the processID Jaeger gave it, so the receiver can match a span to its process in
 * the trace's "processes" (a trace spanning several services has p1, p2, ...).
 */
class SpanProcessIdTest {

  private static JSONObject span(String spanId, String processId, String parentSpanId,
      long startTime) {
    JSONArray references = new JSONArray();
    if (parentSpanId != null) {
      JSONObject ref = new JSONObject();
      ref.put("refType", "CHILD_OF");
      ref.put("spanID", parentSpanId);
      references.add(ref);
    }
    JSONObject span = new JSONObject();
    span.put("traceID", "t1");
    span.put("spanID", spanId);
    span.put("operationName", "op-" + spanId);
    span.put("startTime", startTime);
    span.put("duration", 1000L);
    span.put("tags", new JSONArray());
    span.put("references", references);
    span.put("processID", processId);
    return span;
  }

  private static JSONObject process(String serviceName) {
    JSONObject process = new JSONObject();
    process.put("serviceName", serviceName);
    return process;
  }

  @Test
  void spansKeepTheirProcessId() {
    JSONArray spans = new JSONArray();
    spans.add(span("root", "p1", null, 1_000_000L));
    spans.add(span("child", "p2", "root", 2_000_000L));
    JSONObject processes = new JSONObject();
    processes.put("p1", process("svc-a"));
    processes.put("p2", process("svc-b"));
    JSONObject trace = new JSONObject();
    trace.put("spans", spans);
    trace.put("processes", processes);
    JSONArray data = new JSONArray();
    data.add(trace);
    JSONObject raw = new JSONObject();
    raw.put("data", data);

    TraceInfo info = TraceDataMapper.getInstance().fromRawJaegerData(raw,
        new com.insightfinder.model.message.TraceInfo("t1", "u", "p", "s", "l"));

    SpanDataBody root = info.getTraceDataBody().getSpans().get("root");
    assertThat(root.getProcessID()).isEqualTo("p1");
    SpanDataBody child = root.getChildSpans().get("child");
    assertThat(child.getProcessID()).isEqualTo("p2");

    JSONObject sent = JSON.parseObject(JSON.toJSONString(info.getTraceDataBody()));
    JSONObject sentRoot = sent.getJSONObject("spans").getJSONObject("root");
    assertThat(sentRoot.getString("processID")).isEqualTo("p1");
    assertThat(sentRoot.getJSONObject("childSpans").getJSONObject("child").getString("processID"))
        .isEqualTo("p2");
    assertThat(sent.getJSONObject("processes").keySet()).containsExactlyInAnyOrder("p1", "p2");
  }
}
