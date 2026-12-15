package com.fitllm.orderagent.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

public interface ToolChatClient {

    ObjectNode nextMessage(List<ObjectNode> messages, List<Map<String, Object>> tools);
}
