package com.exteragram.messenger.ai.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.LinkMovementMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.exteragram.messenger.ai.AiController;
import com.exteragram.messenger.ai.chat.ChatAiController;
import com.exteragram.messenger.ai.chat.ChatAiMarkdownHelper;
import com.exteragram.messenger.ai.chat.ChatAiSessionStore;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.ProfileActivity;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Expandable and minimizable interactive AI chat bottom sheet scoped to a Telegram chat/channel/DM.
 * Opening always starts a fresh session; past sessions are saved locally and accessible via History.
 */
public class ChatAiAssistantSheet extends BottomSheet {

    private final ChatActivity parentActivity;
    private final int currentAccount;
    private final long dialogId;
    private final long topicId;
    private final String chatTitle;
    private final MessageObject anchorMessage;

    private ChatAiSessionStore.Session currentSession;
    private ChatAiController.ActiveRequest activeRequest;
    private boolean isGenerating = false;
    private boolean isExpanded = false;
    private boolean isHistoryMode = false;
    private boolean isMinimized = false;
    private boolean isRestoring = false;
    private String activeToolStatus = "";
    private int editingMessageIndex = -1;

    private FrameLayout rootContainer;
    private LinearLayout contentColumn;
    private LinearLayout headerView;
    private TextView titleView;
    private TextView subtitleView;
    private ImageView historyBtn;
    private ImageView newChatBtn;
    private ImageView minimizeBtn;
    private ImageView closeBtn;

    private RecyclerListView messagesListView;
    private MessagesAdapter messagesAdapter;
    private HorizontalScrollView quickChipsScroll;
    private RecyclerListView historyListView;
    private HistoryAdapter historyAdapter;
    private LinearLayout inputBar;
    private EditTextBoldCursor inputEditText;
    private ImageView sendOrStopBtn;

    private LinearLayout minimizedPill;
    private TextView minimizedPillText;

    private final List<ChatAiSessionStore.Session> historySessions = new ArrayList<>();

    public static void show(
            ChatActivity fragment,
            int currentAccount,
            long dialogId,
            long topicId,
            MessageObject anchorMessage
    ) {
        if (fragment == null || fragment.getParentActivity() == null) return;
        if (!AiController.canUseAI()) {
            if (BulletinFactory.canShowBulletin(fragment)) {
                BulletinFactory.of(fragment).createSimpleBulletin(
                        R.drawable.magic_stick,
                        LocaleController.getString(R.string.AIChatNotConfigured)
                ).show();
            }
            return;
        }
        ChatAiAssistantSheet sheet = new ChatAiAssistantSheet(fragment, currentAccount, dialogId, topicId, anchorMessage);
        sheet.show();
    }

    @SuppressLint("NotifyDataSetChanged")
    private ChatAiAssistantSheet(
            ChatActivity fragment,
            int currentAccount,
            long dialogId,
            long topicId,
            MessageObject anchorMessage
    ) {
        super(fragment.getParentActivity(), true, fragment.getResourceProvider());
        this.parentActivity = fragment;
        this.currentAccount = currentAccount;
        this.dialogId = dialogId;
        this.topicId = topicId;
        this.anchorMessage = anchorMessage;
        this.chatTitle = resolveChatTitle(fragment);
        this.currentSession = ChatAiSessionStore.createSession(dialogId, topicId, chatTitle);

        setApplyBottomPadding(false);
        setCanDismissWithSwipe(false);
        smoothKeyboardAnimationEnabled = true;

        Context context = fragment.getParentActivity();
        rootContainer = new FrameLayout(context);
        setCustomView(rootContainer);

        contentColumn = new LinearLayout(context);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        rootContainer.addView(contentColumn, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, getCompactHeightPx()));

        buildDragHandle(context);
        buildHeader(context);
        buildBody(context);
        buildInputBar(context);

        if (anchorMessage != null) {
            inputEditText.setHint(LocaleController.getString(R.string.AskAiAnchorHint));
        }
    }

    private int getCompactHeightPx() {
        return Math.max(dp(340), (int) (AndroidUtilities.displaySize.y * 0.62f));
    }

    private int getExpandedHeightPx() {
        return Math.max(dp(400), AndroidUtilities.displaySize.y - AndroidUtilities.statusBarHeight - dp(16));
    }

    private void buildDragHandle(Context context) {
        FrameLayout handleContainer = new FrameLayout(context);
        handleContainer.setPadding(0, dp(8), 0, dp(2));
        View handle = new View(context);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), Theme.multAlpha(getThemedColor(Theme.key_windowBackgroundWhiteGrayIcon), 0.35f)));
        handleContainer.addView(handle, LayoutHelper.createFrame(36, 4, Gravity.CENTER));
        attachDragResizeListener(handleContainer);
        contentColumn.addView(handleContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachDragResizeListener(View target) {
        final float[] startRawY = new float[1];
        final int[] startHeight = new int[1];
        final boolean[] dragging = new boolean[1];
        target.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startRawY[0] = event.getRawY();
                    startHeight[0] = contentColumn.getHeight();
                    dragging[0] = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dy = event.getRawY() - startRawY[0];
                    if (!dragging[0] && Math.abs(dy) > dp(8)) {
                        dragging[0] = true;
                    }
                    if (dragging[0]) {
                        int minH = dp(180);
                        int maxH = getExpandedHeightPx();
                        int newH = Math.max(minH, Math.min(maxH, (int) (startHeight[0] - dy)));
                        ViewGroup.LayoutParams lp = contentColumn.getLayoutParams();
                        lp.height = newH;
                        contentColumn.setLayoutParams(lp);
                        return true;
                    }
                    return false;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging[0]) {
                        int curH = contentColumn.getHeight();
                        if (curH < dp(200)) {
                            dismiss();
                        } else {
                            isExpanded = curH >= getExpandedHeightPx() - dp(24);
                        }
                        dragging[0] = false;
                        return true;
                    }
                    return false;
            }
            return false;
        });
    }

    private String resolveChatTitle(ChatActivity fragment) {
        if (fragment.getCurrentChat() != null && !TextUtils.isEmpty(fragment.getCurrentChat().title)) {
            return fragment.getCurrentChat().title;
        }
        if (fragment.getCurrentUser() != null) {
            return org.telegram.messenger.UserObject.getUserName(fragment.getCurrentUser());
        }
        return "Chat";
    }

    private void buildHeader(Context context) {
        headerView = new LinearLayout(context);
        LinearLayout header = headerView;
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(6), dp(8), dp(10));
        attachDragResizeListener(header);

        ImageView aiIcon = new ImageView(context);
        aiIcon.setImageResource(R.drawable.magic_stick);
        aiIcon.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteBlueText4), PorterDuff.Mode.MULTIPLY));
        header.addView(aiIcon, LayoutHelper.createLinear(24, 24, 0, 0, 10, 0));

        LinearLayout titles = new LinearLayout(context);
        titles.setOrientation(LinearLayout.VERTICAL);

        titleView = new TextView(context);
        titleView.setText(LocaleController.getString(R.string.AskAiChat));
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        titles.addView(titleView);

        subtitleView = new TextView(context);
        subtitleView.setText(chatTitle);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        subtitleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText3));
        titles.addView(subtitleView);

        header.addView(titles, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        historyBtn = createHeaderButton(context, R.drawable.msg_recent, LocaleController.getString(R.string.AskAiHistory));
        historyBtn.setOnClickListener(v -> toggleHistoryMode());
        header.addView(historyBtn, LayoutHelper.createLinear(38, 38));

        newChatBtn = createHeaderButton(context, R.drawable.msg_add, LocaleController.getString(R.string.AskAiNewChat));
        newChatBtn.setOnClickListener(v -> startNewSession());
        header.addView(newChatBtn, LayoutHelper.createLinear(38, 38));

        minimizeBtn = createHeaderButton(context, R.drawable.arrow_more, LocaleController.getString(R.string.AskAiMinimize));
        minimizeBtn.setOnClickListener(v -> minimizeToBottomBar());
        header.addView(minimizeBtn, LayoutHelper.createLinear(38, 38));

        closeBtn = createHeaderButton(context, R.drawable.msg_close, LocaleController.getString(R.string.Close));
        closeBtn.setOnClickListener(v -> dismiss());
        header.addView(closeBtn, LayoutHelper.createLinear(38, 38));

        contentColumn.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        View divider = new View(context);
        divider.setBackgroundColor(getThemedColor(Theme.key_divider));
        contentColumn.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));
    }

    private ImageView createHeaderButton(Context context, int resId, String desc) {
        ImageView btn = new ImageView(context);
        btn.setScaleType(ImageView.ScaleType.CENTER);
        btn.setImageResource(resId);
        btn.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.MULTIPLY));
        btn.setBackground(Theme.createSelectorDrawable(getThemedColor(Theme.key_listSelector), 1));
        btn.setContentDescription(desc);
        return btn;
    }

    private void buildBody(Context context) {
        FrameLayout bodyContainer = new FrameLayout(context);

        messagesListView = new RecyclerListView(context, resourcesProvider);
        messagesListView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        messagesListView.setPadding(dp(12), dp(8), dp(12), dp(8));
        messagesListView.setClipToPadding(false);
        messagesAdapter = new MessagesAdapter();
        messagesListView.setAdapter(messagesAdapter);
        bodyContainer.addView(messagesListView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        historyListView = new RecyclerListView(context, resourcesProvider);
        historyListView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        historyListView.setVisibility(View.GONE);
        historyAdapter = new HistoryAdapter();
        historyListView.setAdapter(historyAdapter);
        historyListView.setOnItemClickListener((view, position) -> {
            if (position >= 0 && position < historySessions.size()) {
                loadSession(historySessions.get(position));
            }
        });
        bodyContainer.addView(historyListView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        contentColumn.addView(bodyContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        quickChipsScroll = new HorizontalScrollView(context);
        quickChipsScroll.setHorizontalScrollBarEnabled(false);
        quickChipsScroll.setPadding(dp(12), dp(4), dp(12), dp(6));
        LinearLayout chipsRow = new LinearLayout(context);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] prompts = new String[]{
                LocaleController.getString(R.string.AskAiChipSummarize),
                LocaleController.getString(R.string.AskAiChipDecisions),
                LocaleController.getString(R.string.AskAiChipWhoSaid),
                LocaleController.getString(R.string.AskAiChipLinks)
        };
        for (String p : prompts) {
            TextView chip = new TextView(context);
            chip.setText(p);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            chip.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlueText4));
            chip.setPadding(dp(12), dp(6), dp(12), dp(6));
            chip.setBackground(Theme.createRoundRectDrawable(dp(14), Theme.multAlpha(getThemedColor(Theme.key_windowBackgroundWhiteBlueText4), 0.12f)));
            chip.setOnClickListener(v -> sendUserPrompt(p));
            chipsRow.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
        }
        quickChipsScroll.addView(chipsRow);
        contentColumn.addView(quickChipsScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void buildInputBar(Context context) {
        View divider = new View(context);
        divider.setBackgroundColor(getThemedColor(Theme.key_divider));
        contentColumn.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));

        inputBar = new LinearLayout(context);
        inputBar.setOrientation(LinearLayout.HORIZONTAL);
        inputBar.setGravity(Gravity.BOTTOM);
        inputBar.setPadding(dp(12), dp(8), dp(8), dp(8));
        inputBar.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite));
        inputBar.setOnClickListener(v -> {
            inputEditText.requestFocus();
            AndroidUtilities.showKeyboard(inputEditText);
        });

        inputEditText = new EditTextBoldCursor(context);
        inputEditText.setFocusable(true);
        inputEditText.setFocusableInTouchMode(true);
        inputEditText.setHint(LocaleController.getString(R.string.AskAiInputHint));
        inputEditText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        inputEditText.setMaxLines(4);
        inputEditText.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        inputEditText.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        inputEditText.setHintTextColor(getThemedColor(Theme.key_windowBackgroundWhiteHintText));
        inputEditText.setCursorColor(getThemedColor(Theme.key_windowBackgroundWhiteBlueText4));
        inputEditText.setBackground(null);
        inputEditText.setPadding(dp(4), dp(8), dp(4), dp(8));
        inputEditText.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                onSendOrStopClicked();
                return true;
            }
            return false;
        });
        inputEditText.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (editingMessageIndex >= 0 && TextUtils.isEmpty(s)) {
                    editingMessageIndex = -1;
                }
            }
        });
        inputBar.addView(inputEditText, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        sendOrStopBtn = new ImageView(context);
        sendOrStopBtn.setScaleType(ImageView.ScaleType.CENTER);
        sendOrStopBtn.setImageResource(R.drawable.msg_send);
        sendOrStopBtn.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteBlueText4), PorterDuff.Mode.MULTIPLY));
        sendOrStopBtn.setBackground(Theme.createSelectorDrawable(getThemedColor(Theme.key_listSelector), 1));
        sendOrStopBtn.setOnClickListener(v -> onSendOrStopClicked());
        inputBar.addView(sendOrStopBtn, LayoutHelper.createLinear(42, 42));

        contentColumn.addView(inputBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void onSendOrStopClicked() {
        if (isGenerating) {
            if (activeRequest != null) {
                activeRequest.cancel();
            }
            if (currentSession != null && !currentSession.messages.isEmpty()) {
                ChatAiSessionStore.ChatMessage last = currentSession.messages.get(currentSession.messages.size() - 1);
                if ("assistant".equals(last.role) && TextUtils.isEmpty(last.content)) {
                    last.content = "__Paused__";
                    messagesAdapter.notifyItemChanged(currentSession.messages.size() - 1);
                }
            }
            isGenerating = false;
            activeToolStatus = "";
            updateSendButton();
            updateMinimizedPillText();
            return;
        }
        String prompt = inputEditText.getText() != null ? inputEditText.getText().toString().trim() : "";
        if (TextUtils.isEmpty(prompt)) return;
        int editIdx = editingMessageIndex;
        editingMessageIndex = -1;
        inputEditText.setText("");
        if (editIdx >= 0 && currentSession != null && editIdx < currentSession.messages.size()) {
            if (editIdx == 0) {
                currentSession.title = "";
            }
            currentSession.messages.subList(editIdx, currentSession.messages.size()).clear();
            messagesAdapter.notifyDataSetChanged();
        }
        sendUserPrompt(prompt);
    }

    private void startEditUserMessage(int index, String content) {
        if (currentSession == null || index < 0 || index >= currentSession.messages.size()) return;
        if (isGenerating) {
            if (activeRequest != null) {
                activeRequest.cancel();
            }
            if (!currentSession.messages.isEmpty()) {
                ChatAiSessionStore.ChatMessage last = currentSession.messages.get(currentSession.messages.size() - 1);
                if ("assistant".equals(last.role) && TextUtils.isEmpty(last.content)) {
                    last.content = "__Paused__";
                    messagesAdapter.notifyItemChanged(currentSession.messages.size() - 1);
                }
            }
            isGenerating = false;
            activeToolStatus = "";
            updateSendButton();
            updateMinimizedPillText();
        }
        editingMessageIndex = index;
        inputEditText.setText(content != null ? content : "");
        inputEditText.setSelection(inputEditText.length());
        inputEditText.requestFocus();
        AndroidUtilities.showKeyboard(inputEditText);
    }

    @SuppressLint("NotifyDataSetChanged")
    private void sendUserPrompt(String prompt) {
        if (isGenerating) {
            return;
        }
        if (isHistoryMode) {
            toggleHistoryMode();
        }
        quickChipsScroll.setVisibility(View.GONE);

        final ChatAiSessionStore.Session targetSession = currentSession;
        long now = System.currentTimeMillis();
        targetSession.messages.add(new ChatAiSessionStore.ChatMessage("user", prompt, "", now));
        ChatAiSessionStore.ChatMessage assistantPlaceholder = new ChatAiSessionStore.ChatMessage("assistant", "", "", now);
        targetSession.messages.add(assistantPlaceholder);
        final int assistantIndex = targetSession.messages.size() - 1;
        messagesAdapter.notifyDataSetChanged();
        messagesListView.scrollToPosition(assistantIndex);

        isGenerating = true;
        activeToolStatus = LocaleController.getString(R.string.AskAiThinking);
        updateSendButton();
        updateMinimizedPillText();

        List<ChatAiSessionStore.ChatMessage> historySnapshot = new ArrayList<>(
                targetSession.messages.subList(0, assistantIndex));

        activeRequest = ChatAiController.sendMessage(
                currentAccount,
                dialogId,
                topicId,
                chatTitle,
                anchorMessage,
                historySnapshot,
                new ChatAiController.StreamListener() {
                    @Override
                    public void onToolStatus(String statusText) {
                        if (currentSession != targetSession || assistantIndex >= targetSession.messages.size()) return;
                        activeToolStatus = statusText;
                        assistantPlaceholder.toolSummary = buildToolSummaryText(assistantPlaceholder.toolSummary, statusText);
                        messagesAdapter.notifyItemChanged(assistantIndex);
                        updateMinimizedPillText();
                    }

                    @Override
                    public void onStreamUpdate(String fullText) {
                        if (currentSession != targetSession || assistantIndex >= targetSession.messages.size()) return;
                        activeToolStatus = "";
                        assistantPlaceholder.content = fullText;
                        messagesAdapter.notifyItemChanged(assistantIndex);
                        messagesListView.scrollToPosition(assistantIndex);
                    }

                    @Override
                    public void onComplete(String fullText, String toolSummary) {
                        if (currentSession != targetSession || assistantIndex >= targetSession.messages.size()) return;
                        isGenerating = false;
                        activeToolStatus = "";
                        assistantPlaceholder.content = fullText;
                        if (!TextUtils.isEmpty(toolSummary)) {
                            assistantPlaceholder.toolSummary = toolSummary;
                        }
                        ChatAiSessionStore.saveSessionAsync(targetSession);
                        messagesAdapter.notifyItemChanged(assistantIndex);
                        messagesListView.scrollToPosition(assistantIndex);
                        updateSendButton();
                        updateMinimizedPillText();
                    }

                    @Override
                    public void onError(String errorMessage) {
                        if (currentSession != targetSession || assistantIndex >= targetSession.messages.size()) return;
                        isGenerating = false;
                        activeToolStatus = "";
                        if (TextUtils.isEmpty(assistantPlaceholder.content)) {
                            assistantPlaceholder.content = "Error: " + errorMessage;
                        } else {
                            assistantPlaceholder.content = assistantPlaceholder.content + "\n\nError: " + errorMessage;
                        }
                        messagesAdapter.notifyItemChanged(assistantIndex);
                        updateSendButton();
                        updateMinimizedPillText();
                    }
                }
        );
    }

    private static String buildToolSummaryText(String prev, String next) {
        if (TextUtils.isEmpty(prev)) return next;
        if (prev.contains(next)) return prev;
        return prev + " · " + next;
    }

    private void updateSendButton() {
        sendOrStopBtn.setImageResource(isGenerating ? R.drawable.ic_pause : R.drawable.msg_send);
    }

    @SuppressLint("NotifyDataSetChanged")
    private void toggleHistoryMode() {
        isHistoryMode = !isHistoryMode;
        if (isHistoryMode) {
            historySessions.clear();
            historyAdapter.notifyDataSetChanged();
            ChatAiSessionStore.getSessionsForDialogAsync(dialogId, sessions -> {
                if (!isHistoryMode) return;
                historySessions.clear();
                historySessions.addAll(sessions);
                historyAdapter.notifyDataSetChanged();
            });
            historyListView.setVisibility(View.VISIBLE);
            messagesListView.setVisibility(View.GONE);
            quickChipsScroll.setVisibility(View.GONE);
            inputBar.setVisibility(View.GONE);
            titleView.setText(LocaleController.getString(R.string.AskAiHistory));
        } else {
            historyListView.setVisibility(View.GONE);
            messagesListView.setVisibility(View.VISIBLE);
            quickChipsScroll.setVisibility(currentSession.messages.isEmpty() ? View.VISIBLE : View.GONE);
            inputBar.setVisibility(View.VISIBLE);
            titleView.setText(LocaleController.getString(R.string.AskAiChat));
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    private void startNewSession() {
        if (activeRequest != null) {
            activeRequest.cancel();
        }
        isGenerating = false;
        editingMessageIndex = -1;
        activeToolStatus = "";
        currentSession = ChatAiSessionStore.createSession(dialogId, topicId, chatTitle);
        if (isHistoryMode) {
            toggleHistoryMode();
        }
        quickChipsScroll.setVisibility(View.VISIBLE);
        messagesAdapter.notifyDataSetChanged();
        updateSendButton();
        updateMinimizedPillText();
    }

    @SuppressLint("NotifyDataSetChanged")
    private void loadSession(ChatAiSessionStore.Session session) {
        if (activeRequest != null) {
            activeRequest.cancel();
        }
        isGenerating = false;
        editingMessageIndex = -1;
        activeToolStatus = "";
        currentSession = session;
        isHistoryMode = false;
        historyListView.setVisibility(View.GONE);
        messagesListView.setVisibility(View.VISIBLE);
        quickChipsScroll.setVisibility(session.messages.isEmpty() ? View.VISIBLE : View.GONE);
        inputBar.setVisibility(View.VISIBLE);
        titleView.setText(LocaleController.getString(R.string.AskAiChat));
        messagesAdapter.notifyDataSetChanged();
        if (!session.messages.isEmpty()) {
            messagesListView.scrollToPosition(session.messages.size() - 1);
        }
        updateSendButton();
    }

    private void minimizeToBottomBar() {
        AndroidUtilities.hideKeyboard(inputEditText);
        isMinimized = true;
        hide();
        showMinimizedPill();
    }

    private void showMinimizedPill() {
        if (parentActivity == null || !(parentActivity.getFragmentView() instanceof FrameLayout)) {
            return;
        }
        FrameLayout parentRoot = (FrameLayout) parentActivity.getFragmentView();
        if (minimizedPill == null) {
            Context context = parentActivity.getParentActivity();
            minimizedPill = new LinearLayout(context);
            minimizedPill.setOrientation(LinearLayout.HORIZONTAL);
            minimizedPill.setGravity(Gravity.CENTER_VERTICAL);
            minimizedPill.setPadding(dp(8), dp(8), dp(8), dp(8));
            minimizedPill.setBackground(Theme.createRoundRectDrawable(dp(16), getThemedColor(Theme.key_windowBackgroundWhite)));
            minimizedPill.setElevation(dp(6));

            minimizedPill.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(@NonNull View v) {
                }

                @Override
                public void onViewDetachedFromWindow(@NonNull View v) {
                    if (isMinimized && !isRestoring) {
                        dismiss();
                    }
                }
            });

            ImageView closeBtn = new ImageView(context);
            closeBtn.setScaleType(ImageView.ScaleType.CENTER);
            closeBtn.setImageResource(R.drawable.msg_close);
            closeBtn.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.MULTIPLY));
            closeBtn.setOnClickListener(v -> {
                isMinimized = false;
                removeMinimizedPill();
                dismiss();
            });
            minimizedPill.addView(closeBtn, LayoutHelper.createLinear(34, 34, 0, 0, 4, 0));

            ImageView icon = new ImageView(context);
            icon.setImageResource(R.drawable.magic_stick);
            icon.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteBlueText4), PorterDuff.Mode.MULTIPLY));
            minimizedPill.addView(icon, LayoutHelper.createLinear(18, 18, 0, 0, 8, 0));

            minimizedPillText = new TextView(context);
            minimizedPillText.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
            minimizedPillText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            minimizedPillText.setTypeface(AndroidUtilities.bold());
            minimizedPillText.setSingleLine(true);
            minimizedPillText.setEllipsize(TextUtils.TruncateAt.END);
            minimizedPill.addView(minimizedPillText, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

            ImageView restoreArrow = new ImageView(context);
            restoreArrow.setScaleType(ImageView.ScaleType.CENTER);
            restoreArrow.setImageResource(R.drawable.arrow_more);
            restoreArrow.setRotation(180f);
            restoreArrow.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.MULTIPLY));
            minimizedPill.addView(restoreArrow, LayoutHelper.createLinear(34, 34));

            minimizedPill.setOnClickListener(v -> {
                isRestoring = true;
                isMinimized = false;
                removeMinimizedPill();
                isRestoring = false;
                show();
            });
        }
        updateMinimizedPillText();
        if (minimizedPill.getParent() != parentRoot) {
            AndroidUtilities.removeFromParent(minimizedPill);
            FrameLayout.LayoutParams lp = LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT,
                    LayoutHelper.WRAP_CONTENT,
                    Gravity.BOTTOM,
                    8, 0, 8, 0
            );
            lp.bottomMargin = dp(8) + AndroidUtilities.navigationBarHeight;
            parentRoot.addView(minimizedPill, lp);
        }
    }

    private void updateMinimizedPillText() {
        if (minimizedPillText == null) return;
        if (isGenerating && !TextUtils.isEmpty(activeToolStatus)) {
            minimizedPillText.setText(activeToolStatus + "...");
        } else if (isGenerating) {
            minimizedPillText.setText(LocaleController.getString(R.string.AskAiThinking));
        } else {
            minimizedPillText.setText(LocaleController.getString(R.string.AskAiChat) + " · " + chatTitle);
        }
    }

    private void removeMinimizedPill() {
        if (minimizedPill != null) {
            AndroidUtilities.removeFromParent(minimizedPill);
        }
    }

    @Override
    public void dismiss() {
        isMinimized = false;
        if (activeRequest != null) {
            activeRequest.cancel();
        }
        removeMinimizedPill();
        super.dismiss();
    }

    private final ChatAiMarkdownHelper.LinkHandler markdownLinkHandler = new ChatAiMarkdownHelper.LinkHandler() {
        @Override
        public void onUserClick(long userId) {
            minimizeToBottomBar();
            Bundle args = new Bundle();
            args.putLong("user_id", userId);
            parentActivity.presentFragment(new ProfileActivity(args));
        }

        @Override
        public void onMessageClick(int messageId) {
            minimizeToBottomBar();
            parentActivity.scrollToMessageId(messageId, 0, true, 0, true, 0);
        }

        @Override
        public void onExternalUrlClick(String url) {
            Browser.openUrl(getContext(), url);
        }
    };

    private class MessagesAdapter extends RecyclerListView.SelectionAdapter {
        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return false;
        }

        @Override
        public int getItemCount() {
            return currentSession.messages.size();
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context context = parent.getContext();
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setPadding(0, dp(4), 0, dp(4));

            TextView toolPill = new TextView(context);
            toolPill.setTag("tool");
            toolPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
            toolPill.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText3));
            toolPill.setPadding(dp(4), 0, dp(4), dp(3));
            row.addView(toolPill);

            LinearLayout bubble = new LinearLayout(context);
            bubble.setTag("bubble");
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(dp(12), dp(8), dp(12), dp(8));

            TextView body = new TextView(context);
            body.setTag("body");
            body.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            body.setMovementMethod(LinkMovementMethod.getInstance());
            bubble.addView(body);

            LinearLayout actions = new LinearLayout(context);
            actions.setTag("actions");
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setPadding(0, dp(6), 0, 0);

            TextView copyBtn = new TextView(context);
            copyBtn.setTag("copy");
            copyBtn.setText(LocaleController.getString(R.string.Copy));
            copyBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            copyBtn.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlueText4));
            copyBtn.setPadding(0, dp(2), dp(14), dp(2));
            actions.addView(copyBtn);

            TextView draftBtn = new TextView(context);
            draftBtn.setTag("draft");
            draftBtn.setText(LocaleController.getString(R.string.AskAiUseAsDraft));
            draftBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            draftBtn.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlueText4));
            draftBtn.setPadding(0, dp(2), 0, dp(2));
            actions.addView(draftBtn);

            bubble.addView(actions);
            row.addView(bubble, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            return new RecyclerListView.Holder(row);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            ChatAiSessionStore.ChatMessage msg = currentSession.messages.get(position);
            LinearLayout row = (LinearLayout) holder.itemView;
            TextView toolPill = row.findViewWithTag("tool");
            LinearLayout bubble = row.findViewWithTag("bubble");
            TextView body = bubble.findViewWithTag("body");
            LinearLayout actions = bubble.findViewWithTag("actions");
            TextView copyBtn = actions.findViewWithTag("copy");
            TextView draftBtn = actions.findViewWithTag("draft");

            boolean isUser = "user".equals(msg.role);
            row.setGravity(isUser ? Gravity.END : Gravity.START);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) bubble.getLayoutParams();
            lp.gravity = isUser ? Gravity.END : Gravity.START;
            bubble.setLayoutParams(lp);

            if (isUser) {
                toolPill.setVisibility(View.GONE);
                bubble.setBackground(Theme.createRoundRectDrawable(dp(14), getThemedColor(Theme.key_chat_outBubble)));
                body.setTextColor(getThemedColor(Theme.key_chat_messageTextOut));
                body.setMovementMethod(null);
                body.setClickable(false);
                body.setFocusable(false);
                body.setText(msg.content);
                actions.setVisibility(View.GONE);
                bubble.setOnClickListener(v -> {
                    int pos = holder.getAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) {
                        startEditUserMessage(pos, msg.content);
                    }
                });
            } else {
                bubble.setOnClickListener(null);
                bubble.setClickable(false);
                body.setMovementMethod(LinkMovementMethod.getInstance());
                if (!TextUtils.isEmpty(msg.toolSummary)) {
                    toolPill.setText(msg.toolSummary);
                    toolPill.setVisibility(View.VISIBLE);
                } else {
                    toolPill.setVisibility(View.GONE);
                }
                boolean isError = !TextUtils.isEmpty(msg.content) && (msg.content.startsWith("Error: ") || msg.content.contains("\n\nError: "));
                if (isError) {
                    int redColor = getThemedColor(Theme.key_text_RedBold);
                    bubble.setBackground(Theme.createRoundRectDrawable(dp(14), Theme.multAlpha(redColor, 0.12f)));
                    body.setTextColor(redColor);
                } else {
                    bubble.setBackground(Theme.createRoundRectDrawable(dp(14), getThemedColor(Theme.key_windowBackgroundGray)));
                    body.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
                }

                if (TextUtils.isEmpty(msg.content)) {
                    boolean isActiveBubble = isGenerating && position == currentSession.messages.size() - 1;
                    if (isActiveBubble) {
                        body.setText(!TextUtils.isEmpty(activeToolStatus) ? activeToolStatus + "..." : LocaleController.getString(R.string.AskAiThinking));
                    } else {
                        body.setText(ChatAiMarkdownHelper.format(currentAccount, "__No response__", resourcesProvider, markdownLinkHandler));
                    }
                    actions.setVisibility(View.GONE);
                } else {
                    body.setText(ChatAiMarkdownHelper.format(currentAccount, msg.content, resourcesProvider, markdownLinkHandler));
                    actions.setVisibility(View.VISIBLE);
                    draftBtn.setVisibility(isError ? View.GONE : View.VISIBLE);
                    copyBtn.setOnClickListener(v -> {
                        AndroidUtilities.addToClipboard(msg.content);
                        BulletinFactory.of(parentActivity).createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
                    });
                    draftBtn.setOnClickListener(v -> {
                        if (parentActivity.getChatActivityEnterView() != null) {
                            parentActivity.getChatActivityEnterView().setFieldText(msg.content);
                        }
                        minimizeToBottomBar();
                    });
                }
            }
        }
    }

    private class HistoryAdapter extends RecyclerListView.SelectionAdapter {
        private final SimpleDateFormat sdf = new SimpleDateFormat("MMM d, HH:mm", Locale.getDefault());

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @Override
        public int getItemCount() {
            return historySessions.size();
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context context = parent.getContext();
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(10), dp(8), dp(10));
            row.setBackground(Theme.getSelectorDrawable(false));
            row.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(LinearLayout.VERTICAL);

            TextView t1 = new TextView(context);
            t1.setTag("title");
            t1.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            t1.setSingleLine(true);
            t1.setEllipsize(TextUtils.TruncateAt.END);
            t1.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
            texts.addView(t1);

            TextView t2 = new TextView(context);
            t2.setTag("sub");
            t2.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            t2.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText3));
            texts.addView(t2);

            row.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            ImageView del = new ImageView(context);
            del.setTag("del");
            del.setImageResource(R.drawable.msg_delete);
            del.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.MULTIPLY));
            del.setScaleType(ImageView.ScaleType.CENTER);
            row.addView(del, LayoutHelper.createLinear(38, 38));

            return new RecyclerListView.Holder(row);
        }

        @SuppressLint("NotifyDataSetChanged")
        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            ChatAiSessionStore.Session s = historySessions.get(position);
            LinearLayout row = (LinearLayout) holder.itemView;
            TextView t1 = row.findViewWithTag("title");
            TextView t2 = row.findViewWithTag("sub");
            ImageView del = row.findViewWithTag("del");

            t1.setText(!TextUtils.isEmpty(s.title) ? s.title : s.chatTitle);
            t2.setText(s.messages.size() + " msgs · " + sdf.format(new Date(s.updatedAt)));
            del.setOnClickListener(v -> {
                ChatAiSessionStore.deleteSessionAsync(s.id);
                historySessions.remove(s);
                notifyDataSetChanged();
            });
        }
    }
}
