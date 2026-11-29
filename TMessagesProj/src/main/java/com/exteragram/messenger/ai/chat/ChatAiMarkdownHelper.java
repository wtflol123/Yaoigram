package com.exteragram.messenger.ai.chat;

import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.ClickableSpan;
import android.text.style.URLSpan;
import android.view.View;

import androidx.annotation.NonNull;

import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;

/**
 * Renders Telegram standard Markdown (bold, italic, strike, code, pre, spoiler, links)
 * and intercepts {@code tg://user?id=...} and {@code tg://msg?id=...} links so clicking
 * opens the user profile or jumps directly to the cited message.
 */
public final class ChatAiMarkdownHelper {

    public interface LinkHandler {
        void onUserClick(long userId);

        void onMessageClick(int messageId);

        void onExternalUrlClick(String url);
    }

    private ChatAiMarkdownHelper() {
    }

    public static CharSequence format(
            int currentAccount,
            String rawText,
            Theme.ResourcesProvider resourcesProvider,
            LinkHandler linkHandler
    ) {
        if (TextUtils.isEmpty(rawText)) {
            return "";
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(rawText);
        try {
            CharSequence[] arr = new CharSequence[]{sb};
            ArrayList<TLRPC.MessageEntity> entities = MediaDataController.getInstance(currentAccount)
                    .getEntities(arr, true, true);
            sb = arr[0] instanceof SpannableStringBuilder
                    ? (SpannableStringBuilder) arr[0]
                    : new SpannableStringBuilder(arr[0]);

            if (entities != null && !entities.isEmpty()) {
                MessageObject.addEntitiesToText(sb, entities, false, false, false, false);
            }

            if (linkHandler != null) {
                URLSpan[] urlSpans = sb.getSpans(0, sb.length(), URLSpan.class);
                for (URLSpan span : urlSpans) {
                    int start = sb.getSpanStart(span);
                    int end = sb.getSpanEnd(span);
                    int flags = sb.getSpanFlags(span);
                    String url = span.getURL();
                    if (TextUtils.isEmpty(url)) {
                        continue;
                    }
                    sb.removeSpan(span);
                    sb.setSpan(new ClickableSpan() {
                        @Override
                        public void onClick(@NonNull View widget) {
                            handleUrl(url, linkHandler);
                        }

                        @Override
                        public void updateDrawState(@NonNull TextPaint ds) {
                            ds.setColor(Theme.getColor(Theme.key_chat_messageLinkIn, resourcesProvider));
                            ds.setUnderlineText(false);
                        }
                    }, start, end, flags);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return Emoji.replaceEmoji(sb, null, false);
    }

    private static void handleUrl(String url, LinkHandler handler) {
        try {
            Uri uri = Uri.parse(url);
            if ("tg".equalsIgnoreCase(uri.getScheme())) {
                String host = uri.getHost();
                if ("user".equalsIgnoreCase(host)) {
                    String idStr = uri.getQueryParameter("id");
                    if (!TextUtils.isEmpty(idStr)) {
                        handler.onUserClick(Long.parseLong(idStr));
                        return;
                    }
                } else if ("msg".equalsIgnoreCase(host)) {
                    String idStr = uri.getQueryParameter("id");
                    if (!TextUtils.isEmpty(idStr)) {
                        handler.onMessageClick(Integer.parseInt(idStr));
                        return;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        handler.onExternalUrlClick(url);
    }
}
