/*
 * Copyright (c) 2026 Huawei Technologies Co., Ltd.
 * All Rights Reserved.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *    Licensed under the Apache License, Version 2.0 (the "License"); you may
 *    not use this file except in compliance with the License. You may obtain
 *    a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 */

package dev.openan.workflow.engine.client;

import dev.openan.workflow.engine.model.MessageContent;
import dev.openan.workflow.engine.model.ReceivedMessage;
import java.util.*;
import java.util.function.Predicate;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.MessageEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.spec.*;

/** Assembles response snapshots without flattening task/message/artifact metadata. */
public final class ProtocolResponses {
  private ProtocolResponses() {}

  /** Reduces ordered SDK events to final response snapshots. */
  public static List<ReceivedMessage> assemble(Iterable<ClientEvent> events) {
    return reduce(events).snapshots();
  }

  static Accumulator reduce(Iterable<ClientEvent> events) {
    Accumulator accumulator = new Accumulator();
    events.forEach(accumulator::accept);
    return accumulator;
  }

  static MessageContent content(Message message) {
    return message == null
        ? null
        : new MessageContent(
            message.parts(),
            message.metadata(),
            message.extensions() == null ? Set.of() : new LinkedHashSet<>(message.extensions()));
  }

  static boolean terminal(TaskState state) {
    return state == TaskState.TASK_STATE_COMPLETED
        || state == TaskState.TASK_STATE_FAILED
        || state == TaskState.TASK_STATE_CANCELED
        || state == TaskState.TASK_STATE_REJECTED;
  }

  static void appendText(List<Part<?>> parts, StringBuilder text) {
    for (Part<?> part : parts) if (part instanceof TextPart value) text.append(value.text());
  }

  private enum ArtifactKeyKind {
    ID,
    NAME,
    SNAPSHOT,
    STREAM
  }

  private record ArtifactKey(ArtifactKeyKind kind, String value) {
    static ArtifactKey of(Artifact artifact, ArtifactKeyKind origin, int index) {
      if (artifact.artifactId() != null && !artifact.artifactId().isBlank()) {
        return new ArtifactKey(ArtifactKeyKind.ID, artifact.artifactId());
      }
      if (artifact.name() != null && !artifact.name().isBlank()) {
        return new ArtifactKey(ArtifactKeyKind.NAME, artifact.name());
      }
      return new ArtifactKey(origin, Integer.toString(index));
    }

    boolean hasId() {
      return kind == ArtifactKeyKind.ID;
    }
  }

  /** Per-stream accumulator, never shared across tasks or subscriptions. */
  static final class Accumulator {
    private final Map<ArtifactKey, Artifact> artifacts = new LinkedHashMap<>();
    private final Set<ArtifactKey> streamedKeys = new HashSet<>();
    private final Map<String, MessageContent> messages = new LinkedHashMap<>();
    private final Set<String> fallbackMessages = new LinkedHashSet<>();
    private Map<String, Object> taskMetadata = Map.of();
    private MessageContent statusMessage;
    private boolean hasTask;

    void accept(ClientEvent event) {
      if (event instanceof MessageEvent message) {
        Message value = message.getMessage();
        messages.put(value.messageId(), content(value));
        addFallbackMessage(value);
      } else if (event instanceof TaskEvent task) {
        snapshot(task.getTask(), key -> true);
      } else if (event instanceof TaskUpdateEvent update) {
        if (update.getUpdateEvent() instanceof TaskArtifactUpdateEvent artifact) {
          ArtifactKey key =
              ArtifactKey.of(artifact.artifact(), ArtifactKeyKind.STREAM, streamedKeys.size());
          snapshot(update.getTask(), candidate -> candidate.hasId() && !candidate.equals(key));
          append(artifact, key);
        } else {
          snapshot(update.getTask(), ArtifactKey::hasId);
          if (update.getUpdateEvent() instanceof TaskStatusUpdateEvent status) {
            Message message = status.status().message();
            statusMessage = content(message);
            addFallbackMessage(message);
          }
        }
      }
    }

    List<ReceivedMessage> acceptIncrementally(ClientEvent event) {
      if (event instanceof MessageEvent message) {
        Message value = message.getMessage();
        return List.of(new ReceivedMessage(content(value), Map.of(), List.of()));
      }
      accept(event);
      if (event instanceof TaskEvent || event instanceof TaskUpdateEvent) {
        return List.of(taskSnapshot());
      }
      return List.of();
    }

    private void snapshot(Task task, Predicate<ArtifactKey> acceptsArtifact) {
      hasTask = true;
      if (task.metadata() != null) taskMetadata = task.metadata();
      if (task.status() != null) statusMessage = content(task.status().message());
      if (task.artifacts() == null) return;
      int index = 0;
      for (Artifact artifact : task.artifacts()) {
        ArtifactKey key = ArtifactKey.of(artifact, ArtifactKeyKind.SNAPSHOT, index++);
        // The SDK's projected task can contain copies of deltas. The caller limits which
        // artifacts can seed the accumulator from that projection.
        if (acceptsArtifact.test(key) && !streamedKeys.contains(key)) artifacts.put(key, artifact);
      }
    }

    private void append(TaskArtifactUpdateEvent event, ArtifactKey key) {
      Artifact value = event.artifact();
      Artifact previous = artifacts.get(key);
      if (Boolean.TRUE.equals(event.append()) && previous != null) {
        List<Part<?>> parts = new ArrayList<>(previous.parts());
        parts.addAll(value.parts());
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (previous.metadata() != null) metadata.putAll(previous.metadata());
        if (value.metadata() != null) metadata.putAll(value.metadata());
        value =
            new Artifact(
                value.artifactId(),
                value.name() == null || value.name().isEmpty() ? previous.name() : value.name(),
                value.description() == null || value.description().isEmpty()
                    ? previous.description()
                    : value.description(),
                parts,
                metadata,
                value.extensions() == null || value.extensions().isEmpty()
                    ? previous.extensions()
                    : value.extensions());
      }
      artifacts.put(key, value);
      streamedKeys.add(key);
    }

    String responseText() {
      if (artifacts.isEmpty()) return String.join("", fallbackMessages);
      StringBuilder text = new StringBuilder();
      artifacts.values().forEach(artifact -> appendText(artifact.parts(), text));
      return text.toString();
    }

    private void addFallbackMessage(Message message) {
      if (message == null) return;
      StringBuilder text = new StringBuilder();
      appendText(message.parts(), text);
      if (!text.isEmpty()) fallbackMessages.add(text.toString());
    }

    List<ReceivedMessage> snapshots() {
      List<ReceivedMessage> result = new ArrayList<>();
      messages.values().forEach(m -> result.add(new ReceivedMessage(m, Map.of(), List.of())));
      if (hasTask) result.add(taskSnapshot());
      return List.copyOf(result);
    }

    private ReceivedMessage taskSnapshot() {
      return new ReceivedMessage(statusMessage, taskMetadata, new ArrayList<>(artifacts.values()));
    }
  }
}
