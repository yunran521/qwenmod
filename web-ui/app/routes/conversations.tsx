import * as React from "react";

import { useNavigate, useParams } from "react-router";

import {
  ConversationQuickJump,
  getConversationMessageAnchorId,
} from "~/components/conversation-quick-jump";
import { ConversationSidebar } from "~/components/conversation-sidebar";
import {
  Conversation,
  ConversationContent,
  ConversationEmptyState,
  ConversationScrollButton,
} from "~/components/extended/conversation";
import { ChatInput } from "~/components/input/chat-input";
import { ChatMessage } from "~/components/message/chat-message";
import { ChatMessageAvatarRow } from "~/components/message/chat-message-avatar-row";
import { MessageParts } from "~/components/message/message-part";
import { ConversationSearchDialog } from "~/components/conversation-search-button";
import { Button } from "~/components/ui/button";
import { Drawer, DrawerContent } from "~/components/ui/drawer";
import { ResizableHandle, ResizablePanel, ResizablePanelGroup } from "~/components/ui/resizable";
import { Skeleton } from "~/components/ui/skeleton";
import { TypingIndicator } from "~/components/ui/typing-indicator";
import {
  SidebarInset,
  SidebarProvider,
  SidebarTrigger,
  useSidebar,
} from "~/components/ui/sidebar";
import { openConversationSearch } from "~/hooks/use-conversation-search";
import { useIsMobile } from "~/hooks/use-mobile";
import { useWebAutoScroll } from "~/hooks/use-web-preferences";
import { toConversationSummaryUpdate, useConversationList } from "~/hooks/use-conversation-list";
import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { useFolders } from "~/hooks/use-folders";
import { useCurrentModel } from "~/hooks/use-current-model";
import { getAssistantDisplayName, getModelDisplayName } from "~/lib/display";
import { convertConversationToMarkdown, downloadMarkdown } from "~/lib/export-markdown";
import { cn } from "~/lib/utils";
import api, { sse } from "~/services/api";
import { useChatInputStore, useAppStore } from "~/stores";
import { WorkbenchHost } from "~/components/workbench/workbench-host";
import {
  useWorkbench,
  useWorkbenchController,
  WorkbenchProvider,
} from "~/components/workbench/workbench-context";
import {
  type ConversationDto,
  type ConversationQueueDto,
  type MessageNodeDto,
  type MessageDto,
  type ConversationNodeUpdateEventDto,
  type ConversationErrorEventDto,
  type ConversationSnapshotEventDto,
  type SendMessageResponseDto,
  type ProviderModel,
  type Settings,
  type UIMessagePart,
  isNoticeOnly,
} from "~/types";
import { Check, LoaderCircle, MessageSquare } from "lucide-react";
import {
  useStickToBottom,
  type ScrollElements,
  type StickToBottomInstance,
} from "use-stick-to-bottom";
import Logo from "~/components/logo";
import type { PanelImperativeHandle } from "react-resizable-panels";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

// 长会话首屏只挂载最近一部分消息，避免一次性解析/布局几 MB 的 Markdown 与工具块
const INITIAL_VISIBLE_MESSAGES = 30;
const LOAD_MORE_STEP = 30;
import { v4 as uuidv4 } from "uuid";
import i18n from "~/i18n";

type ConversationStreamEvent =
  | ConversationSnapshotEventDto
  | ConversationNodeUpdateEventDto
  | ConversationErrorEventDto;

interface SelectedNodeMessage {
  node: MessageNodeDto;
  message: MessageNodeDto["messages"][number];
}
type ConversationSummaryUpdater = (update: ReturnType<typeof toConversationSummaryUpdate>) => void;

const EDIT_DRAFT_ATTACHMENT_MARK = "__from_message_attachment";
const EDIT_DRAFT_SOURCE_INDEX = "__from_message_source_index";
const EMPTY_INPUT_ATTACHMENTS: UIMessagePart[] = [];
const EMPTY_SUGGESTIONS: string[] = [];

interface EditDraft {
  text: string;
  attachments: UIMessagePart[];
  sourceParts: UIMessagePart[];
  textPartIndex: number | null;
}

type PendingAdmission = "sending" | "steered" | "queued";

interface PendingUserMessage {
  id: string;
  conversationId: string;
  parts: UIMessagePart[];
  createdAt: string;
  /** 发送前该会话已有消息数，用于在服务端消息到达后替换本地待发送气泡 */
  baselineNodeCount: number;
  admission: PendingAdmission;
  steerTiming?: string;
  queueHint?: string;
}

function getSteerTimingLabelKey(timing?: string): string {
  switch (timing) {
    case "AFTER_CURRENT_TOOL":
      return "conversations.pending.steered_after_tool";
    case "CANCEL_PENDING_TOOL":
      return "conversations.pending.steered_cancel_tool";
    case "NEXT_STEP":
    default:
      return "conversations.pending.steered_next_step";
  }
}

function getQueueHintLabelKey(hint?: string): string {
  switch (hint) {
    case "ATTACHMENT_NOT_STEERABLE":
      return "conversations.pending.queued_attachment";
    case "COMPRESSING":
      return "conversations.pending.queued_compressing";
    case "TERMINAL_COMMITTING":
      return "conversations.pending.queued_terminal";
    case "PAUSED":
      return "conversations.pending.queued_paused";
    case "STEER_FALLBACK":
      return "conversations.pending.queued_steer_fallback";
    case "ANSWER_FALSE":
      return "conversations.pending.queued_answer_false";
    case "VOICE_TURN_REQUIRED":
      return "conversations.pending.queued_voice_turn";
    case "NONE":
    default:
      return "conversations.pending.queued";
  }
}

interface EditingSession {
  messageId: string;
  sourceParts: UIMessagePart[];
  textPartIndex: number | null;
}

function createHomeDraftId() {
  return `home-${uuidv4()}`;
}

function truncatePreviewText(value: string, maxLength = 48): string {
  if (value.length <= maxLength) {
    return value;
  }

  return `${value.slice(0, maxLength)}...`;
}

function getQuickJumpPreview(
  message: MessageDto,
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  const textPreview = message.parts
    .filter((part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text")
    .map((part) => part.text.trim())
    .find((text) => text.length > 0);

  if (textPreview) {
    return truncatePreviewText(textPreview.replace(/\s+/g, " "));
  }

  const quotedText = message.quote?.quotedText.trim();
  if (quotedText) return truncatePreviewText(quotedText.replace(/\s+/g, " "));

  const fallbackPart = message.parts.find(Boolean);
  if (!fallbackPart) return t("conversations.preview.empty_message");

  switch (fallbackPart.type) {
    case "notice":
      return truncatePreviewText(fallbackPart.title.trim());
    case "image":
      return t("conversations.preview.image");
    case "video":
      return t("conversations.preview.video");
    case "audio":
      return t("conversations.preview.audio");
    case "document":
      return fallbackPart.fileName.trim().length > 0
        ? t("conversations.preview.document_with_name", {
            name: truncatePreviewText(fallbackPart.fileName.trim(), 32),
          })
        : t("conversations.preview.document");
    case "reasoning":
      return fallbackPart.reasoning.trim().length > 0
        ? truncatePreviewText(fallbackPart.reasoning.trim().replace(/\s+/g, " "))
        : t("conversations.preview.thinking");
    case "tool":
      return fallbackPart.toolName.trim().length > 0
        ? t("conversations.preview.tool_with_name", {
            name: truncatePreviewText(fallbackPart.toolName.trim(), 32),
          })
        : t("conversations.preview.tool_call");
    case "text":
      return t("conversations.preview.empty_message");
  }
}

function isAttachmentPart(
  part: UIMessagePart,
): part is Extract<UIMessagePart, { type: "image" | "video" | "audio" | "document" }> {
  return (
    part.type === "image" ||
    part.type === "video" ||
    part.type === "audio" ||
    part.type === "document"
  );
}

function getLastTextPartIndex(parts: UIMessagePart[]): number | null {
  for (let index = parts.length - 1; index >= 0; index -= 1) {
    if (parts[index]?.type === "text") {
      return index;
    }
  }

  return null;
}

function getDraftSourceIndex(part: UIMessagePart): number | null {
  const value = part.metadata?.[EDIT_DRAFT_SOURCE_INDEX];
  return typeof value === "number" ? value : null;
}

function toEditDraft(message: MessageDto): EditDraft | null {
  const textPartIndex = getLastTextPartIndex(message.parts);
  const text =
    textPartIndex !== null && message.parts[textPartIndex]?.type === "text"
      ? message.parts[textPartIndex].text
      : "";

  const attachments = message.parts.flatMap((part, index) => {
    if (!isAttachmentPart(part)) return [];

    return [
      {
        ...part,
        metadata: {
          ...part.metadata,
          [EDIT_DRAFT_ATTACHMENT_MARK]: true,
          [EDIT_DRAFT_SOURCE_INDEX]: index,
        },
      },
    ];
  });

  if (text.trim().length === 0 && attachments.length === 0 && !message.quote?.quotedText.trim()) {
    return null;
  }

  return {
    text,
    attachments,
    sourceParts: message.parts,
    textPartIndex,
  };
}

function shouldDeleteAttachmentFileOnRemove(part: UIMessagePart): boolean {
  if (!part.metadata) return true;

  return part.metadata[EDIT_DRAFT_ATTACHMENT_MARK] !== true;
}

function stripEditDraftMetadata(parts: UIMessagePart[]): UIMessagePart[] {
  return parts.map((part) => {
    if (!part.metadata) {
      return part;
    }

    const hasEditMark =
      EDIT_DRAFT_ATTACHMENT_MARK in part.metadata || EDIT_DRAFT_SOURCE_INDEX in part.metadata;
    if (!hasEditMark) {
      return part;
    }

    const nextMetadata = { ...part.metadata };
    delete nextMetadata[EDIT_DRAFT_ATTACHMENT_MARK];
    delete nextMetadata[EDIT_DRAFT_SOURCE_INDEX];

    return {
      ...part,
      metadata: Object.keys(nextMetadata).length > 0 ? nextMetadata : undefined,
    };
  });
}

function buildEditedParts(session: EditingSession, draftParts: UIMessagePart[]): UIMessagePart[] {
  const textPart = draftParts.find(
    (part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text",
  );
  const editedText = textPart?.text ?? "";

  const retainedAttachmentIndexes = new Set<number>();
  const appendedAttachments: UIMessagePart[] = [];

  draftParts.forEach((part) => {
    if (!isAttachmentPart(part)) return;

    if (part.metadata?.[EDIT_DRAFT_ATTACHMENT_MARK] === true) {
      const sourceIndex = getDraftSourceIndex(part);
      if (sourceIndex !== null) {
        retainedAttachmentIndexes.add(sourceIndex);
      }
      return;
    }

    appendedAttachments.push(part);
  });

  const preservedParts: UIMessagePart[] = [];

  session.sourceParts.forEach((part, index) => {
    if (session.textPartIndex !== null && index === session.textPartIndex && part.type === "text") {
      preservedParts.push({ ...part, text: editedText });
      return;
    }

    if (isAttachmentPart(part)) {
      if (retainedAttachmentIndexes.has(index)) {
        preservedParts.push(part);
      }
      return;
    }

    preservedParts.push(part);
  });

  if (session.textPartIndex === null && textPart && textPart.text.trim().length > 0) {
    return [textPart, ...preservedParts, ...appendedAttachments];
  }

  return [...preservedParts, ...appendedAttachments];
}

function applyNodeUpdate(
  conversation: ConversationDto,
  event: ConversationNodeUpdateEventDto,
): ConversationDto {
  if (conversation.id !== event.conversationId) {
    return conversation;
  }

  const nextNodes = [...conversation.messages];
  const indexById = nextNodes.findIndex((node) => node.id === event.nodeId);
  const offset = conversation.messageOffset ?? 0;
  const targetIndex = indexById >= 0 ? indexById : event.nodeIndex - offset;

  if (targetIndex < 0) {
    return conversation;
  }

  if (targetIndex < nextNodes.length) {
    nextNodes[targetIndex] = event.node;
  } else if (targetIndex === nextNodes.length) {
    nextNodes.push(event.node);
  } else {
    return conversation;
  }

  return {
    ...conversation,
    messages: nextNodes,
    totalMessages: Math.max(
      conversation.totalMessages ?? (offset + conversation.messages.length),
      event.nodeIndex + 1,
      offset + nextNodes.length,
    ),
    updateAt: event.updateAt,
    isGenerating: event.isGenerating,
  };
}

function mergeConversationSnapshot(
  previous: ConversationDto | null,
  incoming: ConversationDto,
): ConversationDto {
  if (!previous || previous.id !== incoming.id) {
    return incoming;
  }

  const previousOffset = previous.messageOffset ?? 0;
  const incomingOffset = incoming.messageOffset ?? 0;
  if (incomingOffset <= previousOffset) {
    return incoming;
  }

  const prefixCount = incomingOffset - previousOffset;
  if (prefixCount > previous.messages.length) {
    return incoming;
  }

  return {
    ...incoming,
    messages: [...previous.messages.slice(0, prefixCount), ...incoming.messages],
    messageOffset: previousOffset,
    totalMessages: Math.max(
      incoming.totalMessages ?? incoming.messages.length + incomingOffset,
      previous.totalMessages ?? previous.messages.length + previousOffset,
    ),
  };
}

const PendingUserMessageView = React.memo(({ pending }: { pending: PendingUserMessage }) => {
  const { t } = useTranslation("page");
  const message = React.useMemo<MessageDto>(
    () => ({
      id: pending.id,
      role: "USER",
      parts: pending.parts,
      createdAt: pending.createdAt,
    }),
    [pending.createdAt, pending.id, pending.parts],
  );
  const statusText =
    pending.admission === "steered"
      ? t(getSteerTimingLabelKey(pending.steerTiming))
      : pending.admission === "queued"
        ? t(getQueueHintLabelKey(pending.queueHint))
        : t("conversations.pending.sending");
  const isSending = pending.admission === "sending";

  return (
    <div className="min-w-0" data-message-pending="true" data-pending-admission={pending.admission}>
      <div className="flex flex-col gap-4">
        <div className="flex w-full flex-col gap-2">
          <ChatMessageAvatarRow message={message} hasMessageContent loading={false} />
          <div className="flex w-full justify-end">
            <div
              data-message-bubble
              className={cn(
                "flex max-w-[85%] flex-col gap-2 rounded-lg bg-muted px-4 py-3 text-sm",
                isSending ? "opacity-80" : "opacity-90 ring-1 ring-primary/25",
              )}
            >
              <MessageParts parts={pending.parts} loading={false} />
              <div
                className={cn(
                  "flex items-center justify-end gap-1 text-[11px]",
                  isSending ? "text-muted-foreground" : "text-primary",
                )}
              >
                {isSending ? (
                  <LoaderCircle className="size-3 animate-spin" />
                ) : (
                  <Check className="size-3" />
                )}
                <span>{statusText}</span>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>
  );
});

const ConversationTimelineSkeleton = React.memo(() => {
  const { t } = useTranslation("page");
  return (
    <div
      aria-busy="true"
      aria-label={t("conversations.empty_state.loading_title")}
      className="flex w-full flex-col gap-6 py-2"
      data-testid="conversation-skeleton"
      role="status"
    >
      {Array.from({ length: 3 }).map((_, index) => (
        <div key={index} className="space-y-2">
          <div className="flex items-center gap-2">
            <Skeleton className="size-7 rounded-full" />
            <Skeleton className="h-3 w-20" />
          </div>
          <div className="flex justify-end">
            <Skeleton
              className={cn(
                "h-12 rounded-lg",
                index % 2 === 0 ? "w-[58%]" : "w-[42%]",
              )}
            />
          </div>
          <div className="space-y-1.5">
            <Skeleton className="h-3 w-[72%]" />
            <Skeleton className="h-3 w-[64%]" />
            <Skeleton className="h-3 w-[46%]" />
          </div>
        </div>
      ))}
    </div>
  );
});

function ConversationSearchHost({ onSelect }: { onSelect: (id: string) => void }) {
  const { setOpenMobile } = useSidebar();
  const handleSelect = React.useCallback(
    (id: string) => {
      setOpenMobile(false);
      onSelect(id);
    },
    [onSelect, setOpenMobile],
  );
  return <ConversationSearchDialog onSelect={handleSelect} />;
}

function formatQueuePreview(
  { parts, quote }: Pick<MessageDto, "parts" | "quote">,
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  const text = parts
    .filter((part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text")
    .map((part) => part.text.trim())
    .filter(Boolean)
    .join(" ");
  const attachmentCount = parts.filter(isAttachmentPart).length;
  if (text && attachmentCount > 0) {
    return `${truncatePreviewText(text, 48)} · ${t("conversations.queue.attachment_count", {
      count: attachmentCount,
    })}`;
  }
  if (text) return truncatePreviewText(text, 64);
  if (attachmentCount > 0) {
    return t("conversations.queue.attachment_count", { count: attachmentCount });
  }
  return quote?.quotedText.trim() ? "" : t("conversations.queue.empty_message");
}

function canonicalizeJson(value: unknown): string {
  if (Array.isArray(value)) {
    return `[${value.map(canonicalizeJson).join(",")}]`;
  }
  if (value && typeof value === "object") {
    const entries = Object.entries(value as Record<string, unknown>)
      .filter(([, entryValue]) => entryValue !== undefined && entryValue !== null)
      .sort(([left], [right]) => left.localeCompare(right));
    return `{${entries
      .map(([key, entryValue]) => `${JSON.stringify(key)}:${canonicalizeJson(entryValue)}`)
      .join(",")}}`;
  }
  return JSON.stringify(value);
}

function getPartsSignature(parts: UIMessagePart[]): string {
  return canonicalizeJson(parts);
}

function getMessageText(parts: UIMessagePart[]): string {
  return parts
    .filter((part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text")
    .map((part) => part.text.trim())
    .filter(Boolean)
    .join(" ");
}

interface QueueRemovedItem {
  parts?: UIMessagePart[];
  steerText?: string;
}

function QueueQuote({ text }: { text?: string }) {
  if (!text?.trim()) return null;
  return <blockquote className="truncate border-s-2 ps-2 text-muted-foreground">{text}</blockquote>;
}

const ConversationQueuePanel = React.memo(
  ({
    conversationId,
    queue,
    isGenerating = false,
    onItemRemoved,
  }: {
    conversationId: string | null;
    queue?: ConversationQueueDto;
    isGenerating?: boolean;
    onItemRemoved?: (item: QueueRemovedItem) => void;
  }) => {
    const { t } = useTranslation("page");
    const [busyKey, setBusyKey] = React.useState<string | null>(null);
    const hasItems = Boolean(queue && (queue.messages.length > 0 || queue.steers.length > 0));
    const paused = Boolean(queue?.paused);

    if (!conversationId || !queue || !hasItems) {
      return null;
    }

    const runAction = async (key: string, action: () => Promise<unknown>) => {
      if (busyKey) return;
      setBusyKey(key);
      try {
        await action();
      } catch (actionError) {
        toast.error(
          actionError instanceof Error ? actionError.message : t("conversations.queue.action_failed"),
        );
      } finally {
        setBusyKey(null);
      }
    };

    const total = queue.messages.length + queue.steers.length;

    return (
      <div className="mx-auto w-full max-w-[56rem] px-4 pt-2" data-testid="conversation-queue-panel">
        <div className="rounded-2xl border border-border/60 bg-muted/40 px-3 py-2 text-xs">
          <div className="flex items-center justify-between gap-2">
            <div className="font-medium text-muted-foreground">
              {`${t("conversations.queue.title")}${total > 0 ? ` · ${total}` : ""}${
                paused ? ` · ${t("conversations.queue.paused")}` : ""
              }`}
            </div>
            {paused && (
              <Button
                size="sm"
                type="button"
                variant="outline"
                className="h-6 px-2 text-[11px]"
                disabled={busyKey !== null}
                onClick={() => {
                  void runAction("resume", () =>
                    api.post(`conversations/${conversationId}/queue/resume`),
                  );
                }}
              >
                {t("conversations.queue.resume")}
              </Button>
            )}
          </div>
          {hasItems && (
            <div className="mt-1.5 flex max-h-36 flex-col gap-1 overflow-y-auto">
              {queue.steers.map((steer) => (
                <div
                  key={`steer-${steer.id}`}
                  className="flex items-center gap-1.5 rounded-lg bg-background/70 px-2 py-1"
                >
                  <div className="min-w-0 flex-1">
                    <QueueQuote text={steer.quote?.quotedText} />
                    <div className="truncate">{t("conversations.queue.steer", { text: steer.text })}</div>
                    <div className="text-[11px] text-primary">
                      {t(getSteerTimingLabelKey(steer.timing))}
                    </div>
                  </div>
                  <Button
                    size="sm"
                    type="button"
                    variant="ghost"
                    className="h-6 shrink-0 px-2 text-[11px]"
                    disabled={busyKey !== null}
                    onClick={() => {
                      void runAction(`remove-steer-${steer.id}`, async () => {
                        await api.delete(`conversations/${conversationId}/queue/${steer.id}`);
                        onItemRemoved?.({ steerText: steer.text });
                      });
                    }}
                  >
                    {t("conversations.queue.remove")}
                  </Button>
                </div>
              ))}
              {queue.messages.map((message, index) => (
                <div
                  key={`queued-${message.id}`}
                  className="flex items-center gap-1.5 rounded-lg bg-background/70 px-2 py-1"
                >
                  <div className="min-w-0 flex-1">
                    <div className="flex gap-1">
                      <span>{index + 1}.</span>
                      <div className="min-w-0">
                        <QueueQuote text={message.quote?.quotedText} />
                        <div className="truncate">{formatQueuePreview(message, t)}</div>
                      </div>
                    </div>
                    <div className="text-[11px] text-muted-foreground">
                      {message.queueHint === "NONE"
                        ? t("conversations.queue.hint_waiting")
                        : t(getQueueHintLabelKey(message.queueHint))}
                    </div>
                  </div>
                  <Button
                    size="sm"
                    type="button"
                    variant="outline"
                    className="h-6 shrink-0 px-2 text-[11px]"
                    disabled={
                      busyKey !== null ||
                      message.isEditing ||
                      (isGenerating && message.queueHint !== "NONE")
                    }
                    title={
                      isGenerating && message.queueHint !== "NONE"
                        ? t(getQueueHintLabelKey(message.queueHint))
                        : undefined
                    }
                    onClick={() => {
                      void runAction(`send-now-${message.id}`, () =>
                        api.post(`conversations/${conversationId}/queue/${message.id}/send-now`),
                      );
                    }}
                  >
                    {t("conversations.queue.send_now")}
                  </Button>
                  <Button
                    size="sm"
                    type="button"
                    variant="ghost"
                    className="h-6 shrink-0 px-2 text-[11px]"
                    disabled={busyKey !== null || message.isEditing}
                    onClick={() => {
                      void runAction(`remove-${message.id}`, async () => {
                        await api.delete(`conversations/${conversationId}/queue/${message.id}`);
                        onItemRemoved?.({ parts: message.parts });
                      });
                    }}
                  >
                    {t("conversations.queue.remove")}
                  </Button>
                </div>
              ))}
            </div>
          )}
        </div>
      </div>
    );
  },
);

function useConversationDetail(activeId: string | null, updateSummary: ConversationSummaryUpdater) {
  const { t } = useTranslation("page");
  const [detailState, setDetailState] = React.useState<{
    conversationId: string;
    conversation: ConversationDto;
  } | null>(null);
  const [detailLoadingState, setDetailLoading] = React.useState(false);
  const [detailErrorState, setDetailErrorState] = React.useState<{
    conversationId: string;
    message: string;
  } | null>(null);

  const resetDetail = React.useCallback(() => {
    setDetailState(null);
    setDetailErrorState(null);
    setDetailLoading(false);
  }, []);

  React.useEffect(() => {
    if (!activeId) {
      resetDetail();
      return;
    }

    let mounted = true;
    let hasSnapshot = false;
    setDetailState(null);
    setDetailErrorState(null);
    setDetailLoading(true);

    const abortController = new AbortController();

    // 只用 SSE 的初始 snapshot 作为唯一初始数据源，避免详情接口再重复拉一遍完整会话
    void sse<ConversationStreamEvent>(
      `conversations/${activeId}/stream?tail=${INITIAL_VISIBLE_MESSAGES}`,
      {
        onMessage: ({ event, data }) => {
          if (!mounted) return;

          if (event === "error" && data.type === "error") {
            toast.error(data.message);
            return;
          }

          if (event === "snapshot" && data.type === "snapshot") {
            hasSnapshot = true;
            useAppStore.getState().setClockOffset(data.serverTime);
            setDetailState((prev) => ({
              conversationId: activeId,
              conversation: mergeConversationSnapshot(
                prev && prev.conversationId === activeId ? prev.conversation : null,
                data.conversation,
              ),
            }));
            updateSummary(toConversationSummaryUpdate(data.conversation));
            setDetailErrorState(null);
            setDetailLoading(false);
            return;
          }

          if (event !== "node_update" || data.type !== "node_update") return;

          useAppStore.getState().setClockOffset(data.serverTime);
          setDetailState((prev) => {
            if (!prev || prev.conversationId !== activeId) return prev;
            const next = applyNodeUpdate(prev.conversation, data);
            if (next === prev.conversation) return prev;
            if (prev.conversation.isGenerating !== next.isGenerating) {
              updateSummary(toConversationSummaryUpdate(next));
            }
            return { conversationId: prev.conversationId, conversation: next };
          });
          setDetailErrorState(null);
          setDetailLoading(false);
        },
        onError: (streamError) => {
          if (!mounted) return;
          console.error("Conversation detail SSE error:", streamError);
          if (!hasSnapshot) {
            setDetailErrorState({
              conversationId: activeId,
              message: streamError.message || t("conversations.errors.load_detail_failed"),
            });
            setDetailState(null);
            setDetailLoading(false);
          }
        },
      },
      { signal: abortController.signal },
    );

    return () => {
      mounted = false;
      abortController.abort();
    };
  }, [activeId, resetDetail, t, updateSummary]);

  const detail =
    activeId && detailState?.conversationId === activeId ? detailState.conversation : null;
  const detailError =
    activeId && detailErrorState?.conversationId === activeId ? detailErrorState.message : null;
  const detailLoading = Boolean(activeId) && !detailError && (detailLoadingState || !detail);

  const selectedNodeMessages = React.useMemo<SelectedNodeMessage[]>(() => {
    if (!detail) return [];
    return detail.messages.map((node) => ({
      node,
      message: node.messages[node.selectIndex] ?? node.messages[0],
    }));
  }, [detail]);

  const loadEarlierMessages = React.useCallback(async (): Promise<number> => {
    if (!activeId || !detail) return 0;
    const offset = detail.messageOffset ?? 0;
    if (offset <= 0) return 0;

    try {
      const older = await api.get<ConversationDto>(
        `conversations/${activeId}?before=${offset}&tail=${LOAD_MORE_STEP}`,
      );
      const existingIds = new Set(detail.messages.map((node) => node.id));
      const olderNodes = older.messages.filter((node) => !existingIds.has(node.id));
      if (olderNodes.length === 0) return 0;

      setDetailState((prev) => {
        if (!prev || prev.conversationId !== activeId) return prev;
        const ids = new Set(prev.conversation.messages.map((node) => node.id));
        const uniqueOlder = older.messages.filter((node) => !ids.has(node.id));
        if (uniqueOlder.length === 0) return prev;
        return {
          conversationId: activeId,
          conversation: {
            ...prev.conversation,
            messages: [...uniqueOlder, ...prev.conversation.messages],
            messageOffset: Math.min(prev.conversation.messageOffset ?? 0, older.messageOffset ?? 0),
            totalMessages: Math.max(
              prev.conversation.totalMessages ?? prev.conversation.messages.length,
              older.totalMessages ?? older.messages.length,
            ),
          },
        };
      });
      return olderNodes.length;
    } catch (err) {
      toast.error(
        err instanceof Error ? err.message : t("conversations.errors.load_detail_failed"),
      );
      return 0;
    }
  }, [activeId, detail, t]);

  return {
    detail,
    detailLoading,
    detailError,
    selectedNodeMessages,
    loadEarlierMessages,
    resetDetail,
  };
}

function useDraftInputController({
  activeId,
  setActiveId,
  activeNodeCount,
  isHomeRoute,
  homeDraftId,
  setHomeDraftId,
  folderId,
  navigate,
  refreshList,
}: {
  activeId: string | null;
  setActiveId: React.Dispatch<React.SetStateAction<string | null>>;
  activeNodeCount: number;
  isHomeRoute: boolean;
  homeDraftId: string;
  folderId: string | null;
  setHomeDraftId: React.Dispatch<React.SetStateAction<string>>;
  navigate: ReturnType<typeof useNavigate>;
  refreshList: () => void;
}) {
  const { t } = useTranslation("page");
  const draftKey = activeId ?? (isHomeRoute ? homeDraftId : null);
  const draft = useChatInputStore(
    React.useCallback((state) => (draftKey ? state.drafts[draftKey] : undefined), [draftKey]),
  );

  const setDraftText = useChatInputStore((state) => state.setText);
  const addDraftParts = useChatInputStore((state) => state.addParts);
  const removeDraftPart = useChatInputStore((state) => state.removePartAt);
  const getSubmitParts = useChatInputStore((state) => state.getSubmitParts);
  const clearDraft = useChatInputStore((state) => state.clearDraft);

  const inputText = draft?.text ?? "";
  const inputAttachments = draft?.parts ?? EMPTY_INPUT_ATTACHMENTS;

  const [pendingMessages, setPendingMessages] = React.useState<PendingUserMessage[]>([]);
  const pendingTimersRef = React.useRef<Map<string, ReturnType<typeof setTimeout>>>(new Map());

  const removePendingMessage = React.useCallback((id: string) => {
    const timer = pendingTimersRef.current.get(id);
    if (timer) {
      clearTimeout(timer);
      pendingTimersRef.current.delete(id);
    }
    setPendingMessages((prev) => prev.filter((item) => item.id !== id));
  }, []);

  const updatePendingMessage = React.useCallback(
    (id: string, patch: Partial<PendingUserMessage>) => {
      setPendingMessages((prev) =>
        prev.map((item) => (item.id === id ? { ...item, ...patch } : item)),
      );
    },
    [],
  );

  const schedulePendingCleanup = React.useCallback((id: string, delayMs = 5000) => {
    const existing = pendingTimersRef.current.get(id);
    if (existing) {
      clearTimeout(existing);
    }
    const timer = setTimeout(() => {
      pendingTimersRef.current.delete(id);
      setPendingMessages((prev) => prev.filter((item) => item.id !== id));
    }, delayMs);
    pendingTimersRef.current.set(id, timer);
  }, []);

  React.useEffect(() => {
    const timers = pendingTimersRef.current;
    return () => {
      timers.forEach((timer) => clearTimeout(timer));
      timers.clear();
    };
  }, []);

  const handleInputTextChange = React.useCallback(
    (text: string) => {
      if (!draftKey) return;
      setDraftText(draftKey, text);
    },
    [draftKey, setDraftText],
  );

  const handleAddInputParts = React.useCallback(
    (parts: UIMessagePart[]) => {
      if (!draftKey || parts.length === 0) return;
      addDraftParts(draftKey, parts);
    },
    [addDraftParts, draftKey],
  );

  const handleRemoveInputPart = React.useCallback(
    (index: number) => {
      if (!draftKey) return;
      removeDraftPart(draftKey, index);
    },
    [draftKey, removeDraftPart],
  );

  const handleSubmit = React.useCallback(async () => {
    if (!draftKey) return;

    const parts = getSubmitParts(draftKey);
    if (parts.length === 0) return;

    const originalText = inputText;
    const originalParts = inputAttachments;
    const pendingId = `pending-${uuidv4()}`;
    const createdAt = new Date().toISOString();

    const restoreDraft = () => {
      const currentDraft = useChatInputStore.getState().drafts[draftKey];
      const currentText = currentDraft?.text ?? "";
      const currentParts = currentDraft?.parts ?? [];
      if (currentText.length === 0 && currentParts.length === 0) {
        clearDraft(draftKey);
        setDraftText(draftKey, originalText);
        addDraftParts(draftKey, originalParts);
        return;
      }
      // 发送失败时用户可能又输入了新内容，保留新内容并把原草稿接回前面
      setDraftText(
        draftKey,
        originalText && currentText ? `${originalText}\n${currentText}` : originalText || currentText,
      );
      addDraftParts(draftKey, originalParts);
    };

    const addPending = (conversationId: string) => {
      setPendingMessages((prev) => {
        const outstanding = prev.filter(
          (item) => item.conversationId === conversationId && item.admission !== "steered",
        ).length;
        return [
          ...prev,
          {
            id: pendingId,
            conversationId,
            parts,
            createdAt,
            baselineNodeCount: activeNodeCount + outstanding,
            admission: "sending",
          },
        ];
      });
    };

    const applySendResult = (response: SendMessageResponseDto) => {
      if (response.admission === "rejected") {
        throw new Error(t("conversations.pending.rejected"));
      }
      if (response.admission === "steer") {
        const labelKey = getSteerTimingLabelKey(response.steerTiming ?? undefined);
        updatePendingMessage(pendingId, {
          admission: "steered",
          steerTiming: response.steerTiming ?? "NEXT_STEP",
        });
        toast.success(t(labelKey));
        schedulePendingCleanup(pendingId, 3000);
        return;
      }
      if (response.admission === "queue" && (response.queueHint ?? "NONE") !== "NONE") {
        const labelKey = getQueueHintLabelKey(response.queueHint ?? undefined);
        updatePendingMessage(pendingId, {
          admission: "queued",
          queueHint: response.queueHint ?? "NONE",
        });
        toast.info(t(labelKey));
        schedulePendingCleanup(pendingId, 10 * 60 * 1000);
        return;
      }
      schedulePendingCleanup(pendingId, 5000);
    };

    if (activeId) {
      clearDraft(draftKey);
      addPending(activeId);
      try {
        const response = await api.post<SendMessageResponseDto>(
          `conversations/${activeId}/messages`,
          { parts },
        );
        applySendResult(response);
      } catch (error) {
        removePendingMessage(pendingId);
        restoreDraft();
        throw error;
      }
      return;
    }

    const conversationId = uuidv4();
    clearDraft(draftKey);
    addPending(conversationId);
    try {
      const response = await api.post<SendMessageResponseDto>(
        `conversations/${conversationId}/messages`,
        {
          parts,
          folderId,
        },
      );
      applySendResult(response);
    } catch (error) {
      removePendingMessage(pendingId);
      restoreDraft();
      throw error;
    }
    setHomeDraftId(createHomeDraftId());
    setActiveId(conversationId);
    navigate(`/c/${conversationId}`);
    refreshList();
  }, [
    activeId,
    activeNodeCount,
    addDraftParts,
    clearDraft,
    draftKey,
    folderId,
    getSubmitParts,
    inputAttachments,
    inputText,
    navigate,
    refreshList,
    removePendingMessage,
    schedulePendingCleanup,
    setActiveId,
    setDraftText,
    setHomeDraftId,
    t,
    updatePendingMessage,
  ]);

  const replaceDraft = React.useCallback(
    (text: string, parts: UIMessagePart[]) => {
      if (!draftKey) return;
      clearDraft(draftKey);
      setDraftText(draftKey, text);
      addDraftParts(draftKey, parts);
    },
    [addDraftParts, clearDraft, draftKey, setDraftText],
  );

  const clearCurrentDraft = React.useCallback(() => {
    if (!draftKey) return;
    clearDraft(draftKey);
  }, [clearDraft, draftKey]);

  const getCurrentSubmitParts = React.useCallback(() => {
    if (!draftKey) return [];
    return getSubmitParts(draftKey);
  }, [draftKey, getSubmitParts]);

  return {
    draftKey,
    inputText,
    inputAttachments,
    handleInputTextChange,
    handleAddInputParts,
    handleRemoveInputPart,
    handleSubmit,
    pendingMessages,
    removePendingMessage,
    replaceDraft,
    clearCurrentDraft,
    getCurrentSubmitParts,
  };
}

const ConversationTimeline = React.memo(
  ({
    activeId,
    isHomeRoute,
    detailLoading,
    detailError,
    selectedNodeMessages,
    hasEarlierMessages,
    totalMessages,
    onLoadEarlier,
    isGenerating,
    settings,
    conversationAssistantId,
    scrollInstance,
    pendingMessages,
    autoScroll,
    isAtBottom,
    contentClassName,
    onEdit,
    onDelete,
    onFork,
    onRegenerate,
    onSelectBranch,
    onToolApproval,
  }: {
    activeId: string | null;
    isHomeRoute: boolean;
    detailLoading: boolean;
    detailError: string | null;
    selectedNodeMessages: SelectedNodeMessage[];
    hasEarlierMessages: boolean;
    totalMessages: number;
    onLoadEarlier: () => Promise<number>;
    isGenerating: boolean;
    settings: Settings | null;
    conversationAssistantId: string | null;
    scrollInstance: StickToBottomInstance;
    pendingMessages: PendingUserMessage[];
    autoScroll: boolean;
    isAtBottom: boolean;
    contentClassName?: string;
    onEdit: (message: MessageDto) => void | Promise<void>;
    onDelete: (messageId: string) => Promise<void>;
    onFork: (messageId: string) => Promise<void>;
    onRegenerate: (messageId: string) => Promise<void>;
    onSelectBranch: (nodeId: string, selectIndex: number) => Promise<void>;
    onToolApproval: (
      toolCallId: string,
      approved: boolean,
      reason: string,
      answer?: string,
    ) => Promise<void>;
  }) => {
    const { t } = useTranslation("page");
    const {
      scrollRef: conversationScrollRef,
      scrollToBottom: scrollConversationToBottom,
    } = scrollInstance;
    const canQuickJump =
      Boolean(activeId) && !detailLoading && !detailError && selectedNodeMessages.length > 1;
    const quickJumpItems = React.useMemo(
      () =>
        selectedNodeMessages
          .filter(({ message }) => !isNoticeOnly(message))
          .map(({ message }) => ({
            id: message.id,
            role: message.role,
            preview: getQuickJumpPreview(message, t),
          })),
      [selectedNodeMessages, t],
    );
    const [visibleCount, setVisibleCount] = React.useState(INITIAL_VISIBLE_MESSAGES);
    const [loadingEarlier, setLoadingEarlier] = React.useState(false);
    const [pendingJumpId, setPendingJumpId] = React.useState<string | null>(null);
    const [hasNewContent, setHasNewContent] = React.useState(false);
    const initializedConversationRef = React.useRef<string | null>(null);
    const previousPendingCountRef = React.useRef(0);
    const isAtBottomRef = React.useRef(isAtBottom);
    isAtBottomRef.current = isAtBottom;

    const activePendingMessages = React.useMemo(
      () => pendingMessages.filter((pending) => pending.conversationId === activeId),
      [activeId, pendingMessages],
    );
    const selectedUserNodeCount = React.useMemo(
      () =>
        selectedNodeMessages.filter(
          ({ message }) => message.role === "USER" && !isNoticeOnly(message),
        ).length,
      [selectedNodeMessages],
    );
    const visiblePendingMessages = React.useMemo(
      () =>
        activePendingMessages.filter(
          (pending) => selectedUserNodeCount <= pending.baselineNodeCount,
        ),
      [activePendingMessages, selectedUserNodeCount],
    );

    const lastMessage = selectedNodeMessages[selectedNodeMessages.length - 1]?.message;
    const lastMessagePartSignature = lastMessage
      ? lastMessage.parts
          .map((part) => {
            if (part.type === "text") return `t${part.text.length}`;
            if (part.type === "reasoning") return `r${part.reasoning.length}`;
            return part.type;
          })
          .join(",")
      : "";
    const contentKey = `${selectedNodeMessages.length}:${lastMessage?.id ?? ""}:${lastMessagePartSignature}:${isGenerating ? 1 : 0}`;
    const lastContentKeyRef = React.useRef(contentKey);

    React.useEffect(() => {
      setVisibleCount(INITIAL_VISIBLE_MESSAGES);
      setLoadingEarlier(false);
      setPendingJumpId(null);
      setHasNewContent(false);
      initializedConversationRef.current = null;
      const scrollElement = conversationScrollRef.current;
      if (scrollElement) {
        scrollElement.scrollTop = 0;
      }
    }, [activeId, conversationScrollRef]);

    React.useEffect(() => {
      if (!activeId || detailLoading || detailError) return;
      if (initializedConversationRef.current === activeId) return;
      if (selectedNodeMessages.length === 0 && visiblePendingMessages.length === 0) return;
      initializedConversationRef.current = activeId;
      let secondFrame = 0;
      const firstFrame = requestAnimationFrame(() => {
        secondFrame = requestAnimationFrame(() => {
          void scrollConversationToBottom({ animation: "instant", ignoreEscapes: true });
        });
      });
      return () => {
        cancelAnimationFrame(firstFrame);
        if (secondFrame) cancelAnimationFrame(secondFrame);
      };
    }, [
      activeId,
      detailError,
      detailLoading,
      scrollConversationToBottom,
      selectedNodeMessages.length,
      visiblePendingMessages.length,
    ]);

    React.useEffect(() => {
      const previousCount = previousPendingCountRef.current;
      previousPendingCountRef.current = activePendingMessages.length;
      if (!activeId || activePendingMessages.length <= previousCount) return;
      const frame = requestAnimationFrame(() => {
        void scrollConversationToBottom({ animation: "instant", ignoreEscapes: true });
      });
      return () => cancelAnimationFrame(frame);
    }, [activeId, activePendingMessages.length, scrollConversationToBottom]);

    React.useEffect(() => {
      if (lastContentKeyRef.current === contentKey) return;
      lastContentKeyRef.current = contentKey;
      if (!activeId || detailLoading || detailError) return;
      if (initializedConversationRef.current !== activeId) return;
      if (!autoScroll) {
        // 关闭自动滚动时仍提示有新内容，但由用户点击按钮决定是否回到底部
        setHasNewContent(true);
        return;
      }
      if (isAtBottomRef.current) return;
      if (isGenerating || selectedNodeMessages.length > 0) {
        setHasNewContent(true);
      }
    }, [
      activeId,
      autoScroll,
      contentKey,
      detailError,
      detailLoading,
      isGenerating,
      selectedNodeMessages.length,
    ]);

    React.useEffect(() => {
      if (isAtBottom && autoScroll) {
        setHasNewContent(false);
      }
    }, [autoScroll, isAtBottom]);

    React.useEffect(() => {
      const scrollElement = conversationScrollRef.current;
      if (!scrollElement || !activeId) return;
      const handleScroll = () => {
        const distance =
          scrollElement.scrollHeight - scrollElement.scrollTop - scrollElement.clientHeight;
        if (distance <= 72) {
          setHasNewContent(false);
        }
      };
      scrollElement.addEventListener("scroll", handleScroll, { passive: true });
      return () => {
        scrollElement.removeEventListener("scroll", handleScroll);
      };
    }, [activeId, conversationScrollRef]);

    const hiddenMessageCount = Math.max(0, selectedNodeMessages.length - visibleCount);
    const visibleStartIndex = hiddenMessageCount;
    const visibleNodeMessages = selectedNodeMessages.slice(visibleStartIndex);

    React.useEffect(() => {
      if (!pendingJumpId) return;
      const anchor = document.getElementById(getConversationMessageAnchorId(pendingJumpId));
      if (!anchor) return;
      anchor.scrollIntoView({ behavior: "smooth", block: "start" });
      setPendingJumpId(null);
    }, [pendingJumpId, visibleCount, selectedNodeMessages]);

    const restoreScrollAfterPrepend = React.useCallback(
      (previousHeight: number, previousTop: number) => {
        // 在下一帧内容渲染完成后，用高度差把原阅读位置接回来，避免被新插入的历史消息顶走
        requestAnimationFrame(() => {
          requestAnimationFrame(() => {
            const nextScrollElement = conversationScrollRef.current;
            if (!nextScrollElement) return;
            const addedHeight = nextScrollElement.scrollHeight - previousHeight;
            nextScrollElement.scrollTop = previousTop + addedHeight;
          });
        });
      },
      [conversationScrollRef],
    );

    const handleLoadEarlier = React.useCallback(async () => {
      if (loadingEarlier) return;
      const scrollElement = conversationScrollRef.current;
      const previousHeight = scrollElement?.scrollHeight ?? 0;
      const previousTop = scrollElement?.scrollTop ?? 0;

      if (hiddenMessageCount > 0) {
        setVisibleCount((count) =>
          Math.min(selectedNodeMessages.length, count + LOAD_MORE_STEP),
        );
        restoreScrollAfterPrepend(previousHeight, previousTop);
        return;
      }

      if (!hasEarlierMessages) return;
      setLoadingEarlier(true);
      try {
        const added = await onLoadEarlier();
        if (added > 0) {
          setVisibleCount((count) => count + added);
          restoreScrollAfterPrepend(previousHeight, previousTop);
        }
      } finally {
        setLoadingEarlier(false);
      }
    }, [
      conversationScrollRef,
      hasEarlierMessages,
      hiddenMessageCount,
      loadingEarlier,
      onLoadEarlier,
      restoreScrollAfterPrepend,
      selectedNodeMessages.length,
    ]);

    const earlierAvailableCount =
      hiddenMessageCount > 0
        ? Math.min(hiddenMessageCount, LOAD_MORE_STEP)
        : Math.min(LOAD_MORE_STEP, Math.max(0, totalMessages - selectedNodeMessages.length));

    const handleQuickJump = React.useCallback(
      (messageId: string) => {
        const index = selectedNodeMessages.findIndex((item) => item.message.id === messageId);
        if (index < 0) return;
        // 先展开到目标消息附近，等这一帧渲染出锚点后再滚动
        setVisibleCount((count) =>
          Math.max(count, selectedNodeMessages.length - index + 4, INITIAL_VISIBLE_MESSAGES),
        );
        setPendingJumpId(messageId);
      },
      [selectedNodeMessages],
    );

    const assistant = React.useMemo(() => {
      if (!settings || !conversationAssistantId) return null;
      return settings.assistants.find((item) => item.id === conversationAssistantId) ?? null;
    }, [conversationAssistantId, settings]);
    const modelById = React.useMemo(() => {
      const map = new Map<string, ProviderModel>();
      if (!settings) return map;

      for (const provider of settings.providers) {
        for (const model of provider.models) {
          if (!map.has(model.id)) {
            map.set(model.id, model);
          }
        }
      }

      return map;
    }, [settings]);

    return (
      <Conversation className="flex-1 min-h-0" instance={scrollInstance}>
        <ConversationContent
          className={cn("mx-auto w-full max-w-[56rem] gap-5 px-4 py-6", contentClassName)}
        >
          {!activeId && !isHomeRoute && (
            <ConversationEmptyState
              icon={<MessageSquare className="size-10" />}
              title={t("conversations.empty_state.select_title")}
              description={t("conversations.empty_state.select_description")}
            />
          )}
          {activeId && detailLoading && visiblePendingMessages.length === 0 && (
            <ConversationTimelineSkeleton />
          )}
          {activeId && detailError && (
            <ConversationEmptyState
              title={t("conversations.empty_state.error_title")}
              description={detailError}
            />
          )}
          {!detailLoading &&
            !detailError &&
            activeId &&
            selectedNodeMessages.length === 0 &&
            visiblePendingMessages.length === 0 && (
              <ConversationEmptyState
                icon={<MessageSquare className="size-10" />}
                title={t("conversations.empty_state.no_message_title")}
                description={t("conversations.empty_state.no_message_description")}
              />
            )}
          {!detailLoading && !detailError && activeId && earlierAvailableCount > 0 && (
            <div className="flex justify-center">
              <Button
                disabled={loadingEarlier}
                onClick={() => void handleLoadEarlier()}
                size="sm"
                type="button"
                variant="outline"
              >
                {loadingEarlier
                  ? t("conversations.loading_earlier")
                  : t("conversations.load_earlier", { count: earlierAvailableCount })}
              </Button>
            </div>
          )}
          {!detailLoading &&
            !detailError &&
            activeId &&
            visibleNodeMessages.map(({ node, message }, visibleIndex) => {
              const index = visibleStartIndex + visibleIndex;
              const model = message.modelId ? (modelById.get(message.modelId) ?? null) : null;

              return (
                <div
                  key={message.id}
                  id={getConversationMessageAnchorId(message.id)}
                  className="min-w-0 scroll-mt-24"
                >
                  <ChatMessage
                    node={node}
                    message={message}
                    loading={isGenerating && index === selectedNodeMessages.length - 1}
                    isLastMessage={index === selectedNodeMessages.length - 1}
                    assistant={assistant}
                    model={model}
                    onEdit={onEdit}
                    onDelete={onDelete}
                    onFork={onFork}
                    onRegenerate={onRegenerate}
                    onSelectBranch={onSelectBranch}
                    onToolApproval={onToolApproval}
                  />
                </div>
              );
            })}
          {activeId &&
            visiblePendingMessages.map((pending) => (
              <PendingUserMessageView key={pending.id} pending={pending} />
            ))}
          {!detailLoading && !detailError && activeId && isGenerating && (
            <div className="flex items-start py-2">
              <TypingIndicator className="px-1 py-2" />
            </div>
          )}
        </ConversationContent>

        {canQuickJump ? (
          <ConversationQuickJump items={quickJumpItems} onJump={handleQuickJump} />
        ) : null}

        <ConversationScrollButton
          hasNewContent={hasNewContent}
          visible={Boolean(activeId) && !detailLoading && !detailError}
        />
      </Conversation>
    );
  },
);

export function meta() {
  return [
    { title: i18n.t("page:conversations.meta.title") },
    {
      name: "description",
      content: i18n.t("page:conversations.meta.description"),
    },
  ];
}

export default function ConversationsPage() {
  const workbench = useWorkbenchController();

  return (
    <WorkbenchProvider value={workbench}>
      <ConversationsPageInner />
    </WorkbenchProvider>
  );
}

function ConversationsPageInner() {
  const { t } = useTranslation("page");
  const navigate = useNavigate();
  const { id: routeId } = useParams();
  const isHomeRoute = !routeId;
  const isMobile = useIsMobile();
  const { panel, closePanel } = useWorkbench();

  const { settings, assistants, currentAssistantId, currentAssistant } = useCurrentAssistant();
  const {
    folders,
    selectedFolderId,
    setSelectedFolderId,
    createFolder,
    renameFolder,
    deleteFolder,
    moveConversationToFolder,
  } = useFolders(currentAssistantId);
  const {
    conversations,
    activeId,
    setActiveId,
    loading,
    error,
    hasMore,
    loadMore,
    refreshList,
    updateConversationSummary,
  } = useConversationList({
    currentAssistantId,
    routeId,
    autoSelectFirst: !isHomeRoute,
    folderId: selectedFolderId,
  });

  const [homeDraftId, setHomeDraftId] = React.useState(() => createHomeDraftId());
  const [editingSession, setEditingSession] = React.useState<EditingSession | null>(null);

  const { detail, detailLoading, detailError, selectedNodeMessages, loadEarlierMessages, resetDetail } =
    useConversationDetail(activeId, updateConversationSummary);
  const { currentModel, currentProvider } = useCurrentModel(detail);
  const [autoScroll, setAutoScroll] = useWebAutoScroll();
  const autoScrollRef = React.useRef(autoScroll);
  autoScrollRef.current = autoScroll;
  const forceScrollRef = React.useRef(false);
  const handleTargetScrollTop = React.useCallback(
    (targetScrollTop: number, context: ScrollElements) => {
      if (autoScrollRef.current || forceScrollRef.current) {
        return targetScrollTop;
      }
      return context.scrollElement.scrollTop;
    },
    [],
  );
  const stickToBottom = useStickToBottom({
    initial: "instant",
    resize: "instant",
    targetScrollTop: handleTargetScrollTop,
  });
  const rawScrollToBottomRef = React.useRef(stickToBottom.scrollToBottom);
  rawScrollToBottomRef.current = stickToBottom.scrollToBottom;
  const explicitScrollToBottom = React.useCallback<StickToBottomInstance["scrollToBottom"]>(
    (options) => {
      forceScrollRef.current = true;
      const result = rawScrollToBottomRef.current(options);
      if (result instanceof Promise) {
        void result.finally(() => {
          forceScrollRef.current = false;
        });
      } else {
        forceScrollRef.current = false;
      }
      return result;
    },
    [],
  );
  const conversationScroll = React.useMemo<StickToBottomInstance>(
    () => ({
      contentRef: stickToBottom.contentRef,
      scrollRef: stickToBottom.scrollRef,
      scrollToBottom: explicitScrollToBottom,
      stopScroll: stickToBottom.stopScroll,
      isAtBottom: stickToBottom.isAtBottom,
      isNearBottom: stickToBottom.isNearBottom,
      escapedFromLock: stickToBottom.escapedFromLock,
      state: stickToBottom.state,
    }),
    [
      explicitScrollToBottom,
      stickToBottom.contentRef,
      stickToBottom.escapedFromLock,
      stickToBottom.isAtBottom,
      stickToBottom.isNearBottom,
      stickToBottom.scrollRef,
      stickToBottom.state,
      stickToBottom.stopScroll,
    ],
  );

  const activeUserNodeCount = React.useMemo(
    () =>
      selectedNodeMessages.filter(
        ({ message }) => message.role === "USER" && !isNoticeOnly(message),
      ).length,
    [selectedNodeMessages],
  );

  const {
    draftKey,
    inputText,
    inputAttachments,
    handleInputTextChange,
    handleAddInputParts,
    handleRemoveInputPart,
    handleSubmit,
    pendingMessages,
    removePendingMessage,
    replaceDraft,
    clearCurrentDraft,
    getCurrentSubmitParts,
  } = useDraftInputController({
    activeId,
    setActiveId,
    activeNodeCount: activeUserNodeCount,
    isHomeRoute,
    homeDraftId,
    setHomeDraftId,
    folderId: selectedFolderId,
    navigate,
    refreshList,
  });

  React.useEffect(() => {
    if (!activeId) return;
    for (const pending of pendingMessages) {
      if (
        pending.conversationId === activeId &&
        activeUserNodeCount > pending.baselineNodeCount
      ) {
        removePendingMessage(pending.id);
      }
    }
  }, [activeId, activeUserNodeCount, pendingMessages, removePendingMessage]);

  const activeConversation = conversations.find((item) => item.id === activeId);
  const chatSuggestions = detail?.chatSuggestions ?? EMPTY_SUGGESTIONS;

  React.useEffect(() => {
    const base = t("conversations.meta.title");
    document.title = activeConversation?.title ? `${activeConversation.title} - ${base}` : base;
    return () => {
      document.title = base;
    };
  }, [activeConversation?.title, t]);
  const isNewChat = isHomeRoute && !activeId;
  const showSuggestions =
    Boolean(activeId) && !detailLoading && !detailError && chatSuggestions.length > 0;
  const displaySuggestions = showSuggestions ? chatSuggestions : EMPTY_SUGGESTIONS;

  const handleQueueItemRemoved = React.useCallback(
    (item: QueueRemovedItem) => {
      if (!activeId) return;
      const signature = item.parts ? getPartsSignature(item.parts) : null;
      const steerText = item.steerText?.trim() ?? null;
      const itemText = item.parts ? getMessageText(item.parts) : "";
      const itemAttachmentCount = item.parts
        ? item.parts.filter(isAttachmentPart).length
        : 0;
      let removed = false;
      for (const pending of pendingMessages) {
        if (removed || pending.conversationId !== activeId) continue;
        if (signature !== null && pending.admission === "queued") {
          const sameParts = getPartsSignature(pending.parts) === signature;
          const sameFallback =
            getMessageText(pending.parts) === itemText &&
            pending.parts.filter(isAttachmentPart).length === itemAttachmentCount;
          if (sameParts || sameFallback) {
            removePendingMessage(pending.id);
            removed = true;
          }
        } else if (steerText && pending.admission === "steered") {
          if (getMessageText(pending.parts) === steerText) {
            removePendingMessage(pending.id);
            removed = true;
          }
        }
      }
    },
    [activeId, pendingMessages, removePendingMessage],
  );

  const handleSelect = React.useCallback(
    (id: string) => {
      setActiveId(id);
      if (routeId !== id) {
        navigate(`/c/${id}`);
      }
    },
    [navigate, routeId, setActiveId],
  );

  React.useEffect(() => {
    setEditingSession(null);
  }, [activeId]);

  const handleAssistantChange = React.useCallback(
    async (assistantId: string) => {
      await api.post<{ status: string }>("settings/assistant", { assistantId });
      setActiveId(null);
      resetDetail();
      if (routeId) {
        navigate("/", { replace: true });
      }
      refreshList();
    },
    [navigate, refreshList, resetDetail, routeId, setActiveId],
  );

  const handleToolApproval = React.useCallback(
    async (toolCallId: string, approved: boolean, reason: string, answer?: string) => {
      if (!activeId) return;
      await api.post<{ status: string }>(`conversations/${activeId}/tool-approval`, {
        toolCallId,
        approved,
        reason,
        ...(answer != null ? { answer } : {}),
      });
    },
    [activeId],
  );

  const handleRegenerate = React.useCallback(
    async (messageId: string) => {
      if (!activeId) return;
      await api.post<{ status: string }>(`conversations/${activeId}/regenerate`, {
        messageId,
      });
    },
    [activeId],
  );

  const handleSelectBranch = React.useCallback(
    async (nodeId: string, selectIndex: number) => {
      if (!activeId) return;
      await api.post<{ status: string }>(`conversations/${activeId}/nodes/${nodeId}/select`, {
        selectIndex,
      });
    },
    [activeId],
  );

  const handleDeleteMessage = React.useCallback(
    async (messageId: string) => {
      if (!activeId) return;
      await api.delete<{ status: string }>(`conversations/${activeId}/messages/${messageId}`);
    },
    [activeId],
  );

  const handleForkMessage = React.useCallback(
    async (messageId: string) => {
      if (!activeId) return;
      const response = await api.post<{ conversationId: string }>(
        `conversations/${activeId}/fork`,
        {
          messageId,
        },
      );
      setActiveId(response.conversationId);
      navigate(`/c/${response.conversationId}`);
      refreshList();
    },
    [activeId, navigate, refreshList, setActiveId],
  );

  const handleStartEdit = React.useCallback(
    (message: MessageDto) => {
      if (!activeId || (message.role !== "USER" && message.role !== "ASSISTANT")) return;

      const draft = toEditDraft(message);
      if (!draft) return;

      setEditingSession({
        messageId: message.id,
        sourceParts: draft.sourceParts,
        textPartIndex: draft.textPartIndex,
      });
      replaceDraft(draft.text, draft.attachments);
    },
    [activeId, replaceDraft],
  );

  const handleCancelEdit = React.useCallback(() => {
    setEditingSession(null);
    clearCurrentDraft();
  }, [clearCurrentDraft]);

  const handleClickSuggestion = React.useCallback(
    (suggestion: string) => {
      if (editingSession) {
        setEditingSession(null);
      }
      handleInputTextChange(suggestion);
    },
    [editingSession, handleInputTextChange],
  );

  const handleSend = React.useCallback(async () => {
    if (!editingSession) {
      await handleSubmit();
      return;
    }

    if (!activeId) return;

    const draftParts = getCurrentSubmitParts();
    if (draftParts.length === 0) return;

    const nextParts = buildEditedParts(editingSession, draftParts);

    await api.post<{ status: string }>(
      `conversations/${activeId}/messages/${editingSession.messageId}/edit`,
      { parts: stripEditDraftMetadata(nextParts) },
    );

    setEditingSession(null);
    clearCurrentDraft();
  }, [activeId, clearCurrentDraft, editingSession, getCurrentSubmitParts, handleSubmit]);

  const handleTogglePinConversation = React.useCallback(
    async (conversationId: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/pin`);
      refreshList();
    },
    [refreshList],
  );

  const handleRegenerateConversationTitle = React.useCallback(
    async (conversationId: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/regenerate-title`);
      refreshList();
    },
    [refreshList],
  );

  const handleMoveConversation = React.useCallback(
    async (conversationId: string, assistantId: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/move`, { assistantId });
      if (conversationId === activeId) {
        setActiveId(null);
        resetDetail();
        setHomeDraftId(createHomeDraftId());
        if (routeId === conversationId) {
          navigate("/", { replace: true });
        }
      }
      refreshList();
    },
    [activeId, navigate, refreshList, resetDetail, routeId, setActiveId],
  );

  const handleUpdateConversationTitle = React.useCallback(
    async (conversationId: string, title: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/title`, { title });
      refreshList();
    },
    [refreshList],
  );

  const handleDeleteConversation = React.useCallback(
    async (conversationId: string) => {
      await api.delete<Record<string, never>>(`conversations/${conversationId}`, {
        parseJson: (raw) => (raw ? JSON.parse(raw) : {}),
      });
      if (conversationId === activeId) {
        setActiveId(null);
        resetDetail();
        setHomeDraftId(createHomeDraftId());
        if (routeId === conversationId) {
          navigate("/", { replace: true });
        }
      }
      refreshList();
    },
    [activeId, navigate, refreshList, resetDetail, routeId, setActiveId],
  );

  const handleSelectFolder = React.useCallback(
    (folderId: string | null) => {
      setSelectedFolderId(folderId);
    },
    [setSelectedFolderId],
  );

  const handleCreateFolder = React.useCallback(
    async (name: string) => {
      await createFolder(name);
    },
    [createFolder],
  );

  const handleRenameFolder = React.useCallback(
    async (id: string, name: string) => {
      await renameFolder(id, name);
    },
    [renameFolder],
  );

  const handleDeleteFolder = React.useCallback(
    async (id: string) => {
      await deleteFolder(id);
      refreshList();
    },
    [deleteFolder, refreshList],
  );

  const handleMoveConversationToFolder = React.useCallback(
    async (conversationId: string, folderId: string | null) => {
      await moveConversationToFolder(conversationId, folderId);
      refreshList();
    },
    [moveConversationToFolder, refreshList],
  );

  const handleCreateConversation = React.useCallback(() => {
    closePanel();
    setActiveId(null);
    resetDetail();
    setHomeDraftId(createHomeDraftId());

    if (routeId) {
      navigate("/");
    }
  }, [closePanel, navigate, resetDetail, routeId, setActiveId]);

  const handleStop = React.useCallback(async () => {
    if (!activeId) return;
    await api.post<{ status: string }>(`conversations/${activeId}/stop`);
  }, [activeId]);

  // 桌面端常用快捷键：Esc 停止、Ctrl/⌘+Home/End 滚动顶/底、Alt+R 重生成、Ctrl/⌘+K 搜索、Ctrl/⌘+Shift+O 新建
  React.useEffect(() => {
    const isEditableTarget = (target: EventTarget | null) => {
      if (!(target instanceof HTMLElement)) return false;
      return (
        target.isContentEditable ||
        target.tagName === "INPUT" ||
        target.tagName === "TEXTAREA" ||
        target.tagName === "SELECT"
      );
    };

    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.isComposing) return;
      const otherDialogOpen = Boolean(
        document.querySelector('[role="dialog"]:not([data-mobile="true"])'),
      );
      if (otherDialogOpen) return;

      const mod = event.metaKey || event.ctrlKey;
      const key = event.key.toLowerCase();
      const isSearchShortcut = mod && !event.shiftKey && !event.altKey && key === "k";
      const isNewShortcut = mod && event.shiftKey && !event.altKey && key === "o";
      const mobileSidebarOpen = Boolean(
        document.querySelector('[role="dialog"][data-mobile="true"]'),
      );
      // 移动端侧边栏是模态 Sheet：只放行打开搜索/新建对话，Esc 留给 Radix 关闭侧边栏
      if (mobileSidebarOpen && !isSearchShortcut && !isNewShortcut) return;

      if (key === "escape" && !mod && !event.altKey && !event.shiftKey) {
        if (activeId && detail?.isGenerating) {
          event.preventDefault();
          void handleStop();
        }
        return;
      }

      if (isSearchShortcut) {
        event.preventDefault();
        openConversationSearch();
        return;
      }

      if (isNewShortcut) {
        event.preventDefault();
        handleCreateConversation();
        return;
      }

      if (mod && !event.shiftKey && !event.altKey && (key === "home" || key === "end")) {
        event.preventDefault();
        if (key === "home") {
          stickToBottom.scrollRef.current?.scrollTo({ top: 0, behavior: "smooth" });
        } else {
          void explicitScrollToBottom({ animation: "smooth" });
        }
        return;
      }

      if (event.altKey && !mod && !event.shiftKey && key === "r") {
        if (isEditableTarget(event.target)) return;
        if (!activeId || detailLoading || detailError || detail?.isGenerating) return;
        const lastMessage = selectedNodeMessages[selectedNodeMessages.length - 1]?.message;
        if (!lastMessage) return;
        event.preventDefault();
        if (
          lastMessage.role === "USER" &&
          !window.confirm(i18n.t("message:chat_message.regenerate_from_user_confirm"))
        ) {
          return;
        }
        void handleRegenerate(lastMessage.id);
      }
    };

    window.addEventListener("keydown", handleKeyDown);
    return () => {
      window.removeEventListener("keydown", handleKeyDown);
    };
  }, [
    activeId,
    detail?.isGenerating,
    detailError,
    detailLoading,
    explicitScrollToBottom,
    handleCreateConversation,
    handleRegenerate,
    handleStop,
    selectedNodeMessages,
    stickToBottom.scrollRef,
  ]);

  const hasWorkbenchPanel = Boolean(panel);
  const workbenchPanelRef = React.useRef<PanelImperativeHandle | null>(null);

  React.useEffect(() => {
    if (isMobile) return;

    const workbenchPanel = workbenchPanelRef.current;
    if (!workbenchPanel) return;

    if (hasWorkbenchPanel) {
      workbenchPanel.expand();
    } else {
      workbenchPanel.collapse();
    }
  }, [hasWorkbenchPanel, isMobile]);

  const chatContent = (
    <div
      className={cn("flex flex-1 flex-col min-h-0 overflow-hidden", isNewChat && "justify-center")}
    >
      {!isNewChat && (
        <div className="relative flex min-h-0 flex-1">
          <ConversationTimeline
            activeId={activeId}
            isHomeRoute={isHomeRoute}
            detailLoading={detailLoading}
            detailError={detailError}
            selectedNodeMessages={selectedNodeMessages}
            hasEarlierMessages={(detail?.messageOffset ?? 0) > 0}
            totalMessages={detail?.totalMessages ?? selectedNodeMessages.length}
            onLoadEarlier={loadEarlierMessages}
            isGenerating={detail?.isGenerating ?? false}
            settings={settings}
            conversationAssistantId={detail?.assistantId ?? null}
            scrollInstance={conversationScroll}
            pendingMessages={pendingMessages}
            autoScroll={autoScroll}
            isAtBottom={conversationScroll.isAtBottom}
            onEdit={handleStartEdit}
            onDelete={handleDeleteMessage}
            onFork={handleForkMessage}
            onRegenerate={handleRegenerate}
            onSelectBranch={handleSelectBranch}
            onToolApproval={handleToolApproval}
          />
        </div>
      )}

      <div>
        {isNewChat && (
          <div className="mb-4 text-center">
            <div className="mb-3 flex justify-center">
              <Logo className="size-16 rounded-2xl" />
            </div>
            <p className="text-lg text-muted-foreground">{t("conversations.welcome_prompt")}</p>
          </div>
        )}
        <ConversationQueuePanel
          conversationId={activeId}
          queue={detail?.queue}
          isGenerating={detail?.isGenerating ?? false}
          onItemRemoved={handleQueueItemRemoved}
        />
        <ChatInput
          value={inputText}
          attachments={inputAttachments}
          conversation={detail}
          ready={draftKey !== null}
          isGenerating={detail?.isGenerating ?? false}
          disabled={detailLoading || Boolean(detailError)}
          onValueChange={handleInputTextChange}
          onAddParts={handleAddInputParts}
          suggestions={displaySuggestions}
          onSuggestionClick={handleClickSuggestion}
          isEditing={Boolean(editingSession)}
          onCancelEdit={editingSession ? handleCancelEdit : undefined}
          shouldDeleteFileOnRemove={shouldDeleteAttachmentFileOnRemove}
          onRemovePart={handleRemoveInputPart}
          onSend={handleSend}
          onStop={activeId ? handleStop : undefined}
          onExportConversation={
            detail && (detail.totalMessages ?? detail.messages.length) > 0
              ? async (includeReasoning: boolean) => {
                  let exportDetail = detail;
                  if ((detail.messageOffset ?? 0) > 0) {
                    try {
                      exportDetail = await api.get<ConversationDto>(`conversations/${detail.id}`);
                    } catch (err) {
                      toast.error(
                        err instanceof Error
                          ? err.message
                          : t("conversations.errors.load_detail_failed"),
                      );
                      return;
                    }
                  }
                  const content = convertConversationToMarkdown(exportDetail, includeReasoning);
                  const filename = `${exportDetail.title || "conversation"}.md`;
                  downloadMarkdown(content, filename);
                }
              : undefined
          }
        />
      </div>
    </div>
  );

  return (
    <SidebarProvider defaultOpen className="h-svh overflow-hidden">
      <ConversationSearchHost onSelect={handleSelect} />
      <ConversationSidebar
        conversations={conversations}
        activeId={activeId}
        loading={loading}
        error={error}
        hasMore={hasMore}
        loadMore={loadMore}
        userName={
          settings?.displaySetting.userNickname?.trim() || t("conversations.user.default_name")
        }
        userAvatar={settings?.displaySetting.userAvatar}
        assistants={assistants}
        assistantTags={settings?.assistantTags ?? []}
        currentAssistantId={currentAssistantId}
        onSelect={handleSelect}
        onAssistantChange={handleAssistantChange}
        onPin={handleTogglePinConversation}
        onRegenerateTitle={handleRegenerateConversationTitle}
        onMoveToAssistant={handleMoveConversation}
        onUpdateTitle={handleUpdateConversationTitle}
        onDelete={handleDeleteConversation}
        onCreateConversation={handleCreateConversation}
        webAuthEnabled={settings?.webServerJwtEnabled === true}
        autoScroll={autoScroll}
        onAutoScrollChange={setAutoScroll}
        folders={folders}
        selectedFolderId={selectedFolderId}
        onSelectFolder={handleSelectFolder}
        onCreateFolder={handleCreateFolder}
        onRenameFolder={handleRenameFolder}
        onDeleteFolder={handleDeleteFolder}
        onMoveToFolder={handleMoveConversationToFolder}
      />
      <SidebarInset className="flex min-h-svh flex-col overflow-hidden">
        <div className="flex items-center gap-2 border-b px-4 py-3">
          <SidebarTrigger />
          <div className="min-w-0 flex-1">
            <div className="truncate text-sm text-muted-foreground">
              {activeConversation
                ? activeConversation.title
                : t("conversations.header.select_conversation")}
            </div>
            {currentModel && currentProvider ? (
              <div className="truncate text-xs text-muted-foreground/80">
                {`${getAssistantDisplayName(currentAssistant?.name)} / ${getModelDisplayName(currentModel.displayName, currentModel.modelId)} (${currentProvider.name})`}
              </div>
            ) : null}
          </div>
        </div>

        {!isMobile ? (
          <ResizablePanelGroup orientation="horizontal" className="min-h-0 flex-1">
            <ResizablePanel
              defaultSize={hasWorkbenchPanel ? 64 : 100}
              minSize={40}
              className="flex min-h-0 flex-col"
            >
              {chatContent}
            </ResizablePanel>
            <ResizableHandle
              withHandle
              className={cn(!hasWorkbenchPanel && "pointer-events-none opacity-0")}
            />
            <ResizablePanel
              defaultSize={hasWorkbenchPanel ? 36 : 0}
              minSize={24}
              collapsible
              collapsedSize={0}
              panelRef={workbenchPanelRef}
              className="flex min-h-0 flex-col"
            >
              {panel ? (
                <WorkbenchHost panel={panel} onClose={closePanel} className="border-l-0" />
              ) : null}
            </ResizablePanel>
          </ResizablePanelGroup>
        ) : (
          chatContent
        )}

        {isMobile && panel ? (
          <Drawer
            open={hasWorkbenchPanel}
            onOpenChange={(open) => {
              if (!open) {
                closePanel();
              }
            }}
            direction="bottom"
          >
            <DrawerContent className="h-[85vh] max-h-[85vh]">
              <WorkbenchHost panel={panel} onClose={closePanel} className="border-l-0" />
            </DrawerContent>
          </Drawer>
        ) : null}
      </SidebarInset>
    </SidebarProvider>
  );
}
