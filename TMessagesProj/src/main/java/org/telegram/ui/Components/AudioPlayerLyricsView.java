package org.telegram.ui.Components;

import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.LinearSmoothScroller;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.LyricsController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;

import java.util.ArrayList;
import java.util.List;

import xyz.nextalone.nagram.NaConfig;

public class AudioPlayerLyricsView extends FrameLayout implements NotificationCenter.NotificationCenterDelegate {

    private final int currentAccount;
    private final Theme.ResourcesProvider resourcesProvider;
    private final RecyclerListView listView;
    private final LinearLayoutManager layoutManager;
    private final LyricsAdapter adapter;
    private final TextView emptyView;

    private String currentLyricsKey;
    private int activeLyricIdx = -1;
    private int topPadding;

    public AudioPlayerLyricsView(Context context, int currentAccount, Theme.ResourcesProvider resourcesProvider) {
        super(context);
        this.currentAccount = currentAccount;
        this.resourcesProvider = resourcesProvider;

        setVisibility(View.GONE);
        setBackgroundColor(getThemedColor(Theme.key_dialogBackground));

        listView = new RecyclerListView(context) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int h = MeasureSpec.getSize(heightSpec);
                int centerPad = Math.max(0, (h - AndroidUtilities.dp(40)) / 2);
                int padTop = Math.max(topPadding, centerPad);
                if (getPaddingTop() != padTop || getPaddingBottom() != centerPad) {
                    setPadding(0, padTop, 0, centerPad);
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        listView.setClipToPadding(false);
        listView.setLayoutManager(layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setHorizontalScrollBarEnabled(false);
        listView.setVerticalScrollBarEnabled(false);
        listView.setAdapter(adapter = new LyricsAdapter(context));
        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= adapter.lines.size()) {
                return;
            }
            LyricsController.LyricLine line = adapter.lines.get(position);
            if (TextUtils.isEmpty(line.text)) {
                return;
            }
            MessageObject msg = MediaController.getInstance().getPlayingMessageObject();
            if (msg == null || !msg.isMusic()) {
                return;
            }
            double durationSec = msg.getDuration();
            if (durationSec <= 0) {
                return;
            }
            float progress = (float) Math.max(0.0, Math.min(1.0, line.timeMs / (durationSec * 1000.0)));
            MediaController.getInstance().seekToProgress(msg, progress);
        });
        ThemeBind.listGlowColor(listView, Theme.key_dialogScrollGlow, resourcesProvider);
        addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        emptyView = new TextView(context);
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setText(LocaleController.getString(R.string.PlayerNoLyrics));
        emptyView.setTextColor(getThemedColor(Theme.key_player_time));
        emptyView.setVisibility(View.GONE);
        addView(emptyView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 32, 0, 32, 0));

        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.messagePlayingDidSeek);
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.lyricsDidLoad);
    }

    public static boolean isEnabledForCurrentTrack() {
        MessageObject msg = MediaController.getInstance().getPlayingMessageObject();
        return msg != null && msg.isMusic() && NaConfig.INSTANCE.getShowLyricsInPlayerSheet().Bool();
    }

    public void detach() {
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingDidSeek);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.lyricsDidLoad);
    }

    public void setTopPadding(int topPadding) {
        if (this.topPadding != topPadding) {
            this.topPadding = topPadding;
            listView.requestLayout();
            ViewGroup.LayoutParams lp = emptyView.getLayoutParams();
            if (lp instanceof FrameLayout.LayoutParams) {
                ((FrameLayout.LayoutParams) lp).topMargin = topPadding / 2;
                emptyView.setLayoutParams(lp);
            }
        }
    }

    public void onTrackChanged(MessageObject messageObject, boolean sameMessageObject) {
        String key = messageObject != null ? LyricsController.getInstance().buildKey(messageObject) : null;
        if (!sameMessageObject || !TextUtils.equals(key, currentLyricsKey)) {
            currentLyricsKey = key;
            activeLyricIdx = -1;
        }
        if (getVisibility() == View.VISIBLE && messageObject != null && messageObject.isMusic()) {
            LyricsController.getInstance().requestLyrics(messageObject);
            bind(messageObject);
        }
    }

    public void requestAndBindCurrent() {
        MessageObject msg = MediaController.getInstance().getPlayingMessageObject();
        if (msg != null && msg.isMusic()) {
            currentLyricsKey = LyricsController.getInstance().buildKey(msg);
            LyricsController.getInstance().requestLyrics(msg);
            bind(msg);
        } else {
            bind(null);
        }
    }

    public void ensureBoundForCurrentTrack() {
        MessageObject msg = MediaController.getInstance().getPlayingMessageObject();
        if (msg == null || !msg.isMusic()) {
            bind(null);
            return;
        }
        String key = LyricsController.getInstance().buildKey(msg);
        if (TextUtils.equals(key, currentLyricsKey) && listView.getVisibility() == View.VISIBLE && !adapter.lines.isEmpty()) {
            return;
        }
        currentLyricsKey = key;
        activeLyricIdx = -1;
        LyricsController.getInstance().requestLyrics(msg);
        bind(msg);
    }

    public void syncProgress(MessageObject messageObject, boolean animated) {
        if (getVisibility() != View.VISIBLE || listView.getVisibility() != View.VISIBLE
                || adapter.lines.isEmpty() || messageObject == null || !messageObject.isMusic()) {
            return;
        }
        long posMs = MediaController.getInstance().getProgressMs(messageObject);
        if (posMs <= 0 && messageObject.audioProgress > 0f && messageObject.getDuration() > 0) {
            posMs = (long) (messageObject.audioProgress * messageObject.getDuration() * 1000.0);
        }
        int idx = LyricsController.findLineIndex(adapter.lines, posMs);
        if (idx == activeLyricIdx && animated) {
            return;
        }
        int prev = activeLyricIdx;
        activeLyricIdx = idx;
        if (idx != prev) {
            if (prev >= 0 && prev < adapter.lines.size()) {
                adapter.notifyItemChanged(prev);
            }
            if (idx >= 0 && idx < adapter.lines.size()) {
                adapter.notifyItemChanged(idx);
            }
        }
        if (idx >= 0) {
            scrollToCenter(idx, animated);
        } else if (!animated) {
            scrollToCenter(0, false);
        }
    }

    public void updateColors(int sheetBackground) {
        setBackgroundColor(sheetBackground);
        emptyView.setTextColor(getThemedColor(Theme.key_player_time));
        adapter.notifyDataSetChanged();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.messagePlayingDidSeek) {
            MessageObject msg = MediaController.getInstance().getPlayingMessageObject();
            if (msg != null && msg.isMusic()) {
                syncProgress(msg, false);
            }
        } else if (id == NotificationCenter.lyricsDidLoad) {
            String key = args != null && args.length > 0 && args[0] instanceof String ? (String) args[0] : null;
            if (key != null && TextUtils.equals(key, currentLyricsKey) && getVisibility() == View.VISIBLE) {
                MessageObject msg = MediaController.getInstance().getPlayingMessageObject();
                if (msg != null && msg.isMusic()) {
                    bind(msg);
                }
            }
        }
    }

    private void bind(MessageObject messageObject) {
        if (messageObject == null || !messageObject.isMusic()) {
            adapter.setLines(null);
            listView.setVisibility(View.GONE);
            emptyView.setVisibility(View.GONE);
            activeLyricIdx = -1;
            return;
        }
        LyricsController.LyricsEntry entry = LyricsController.getInstance().getLyrics(messageObject);
        if (entry == null || entry.notFound || entry.lines == null || entry.lines.isEmpty()) {
            adapter.setLines(null);
            listView.setVisibility(View.GONE);
            emptyView.setVisibility(View.VISIBLE);
            activeLyricIdx = -1;
            return;
        }
        emptyView.setVisibility(View.GONE);
        listView.setVisibility(View.VISIBLE);
        adapter.setLines(entry.lines);
        syncProgress(messageObject, false);
    }

    private void scrollToCenter(int position, boolean animated) {
        if (position < 0 || position >= adapter.getItemCount()) {
            return;
        }
        if (!animated || listView.getHeight() <= 0) {
            int offset = 0;
            int h = listView.getHeight();
            RecyclerView.ViewHolder vh = h > 0 ? listView.findViewHolderForAdapterPosition(position) : null;
            if (vh != null && vh.itemView.getHeight() > 0) {
                offset = ((h - vh.itemView.getHeight()) / 2) - listView.getPaddingTop();
            }
            layoutManager.scrollToPositionWithOffset(position, offset);
            return;
        }
        LinearSmoothScroller scroller = new LinearSmoothScroller(getContext()) {
            @Override
            public int calculateDtToFit(int viewStart, int viewEnd, int boxStart, int boxEnd, int snapPreference) {
                return (boxStart + (boxEnd - boxStart) / 2) - (viewStart + (viewEnd - viewStart) / 2);
            }

            @Override
            protected float calculateSpeedPerPixel(DisplayMetrics displayMetrics) {
                return 100f / displayMetrics.densityDpi;
            }
        };
        scroller.setTargetPosition(position);
        layoutManager.startSmoothScroll(scroller);
    }

    private int getThemedColor(int key) {
        return Theme.getColor(key, resourcesProvider);
    }

    private class LyricsAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;
        private final ArrayList<LyricsController.LyricLine> lines = new ArrayList<>();

        LyricsAdapter(Context context) {
            this.context = context;
        }

        void setLines(List<LyricsController.LyricLine> newLines) {
            lines.clear();
            if (newLines != null) {
                lines.addAll(newLines);
            }
            notifyDataSetChanged();
        }

        @Override
        public int getItemCount() {
            return lines.size();
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int pos = holder.getAdapterPosition();
            return pos >= 0 && pos < lines.size() && !TextUtils.isEmpty(lines.get(pos).text);
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            TextView tv = new TextView(context);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), AndroidUtilities.dp(8));
            tv.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(tv);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            TextView tv = (TextView) holder.itemView;
            LyricsController.LyricLine line = lines.get(position);
            if (TextUtils.isEmpty(line.text)) {
                tv.setText("");
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                tv.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(4), AndroidUtilities.dp(24), AndroidUtilities.dp(4));
            } else {
                boolean active = position == activeLyricIdx;
                tv.setText(line.text);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, active ? 18 : 15);
                tv.setTypeface(active ? AndroidUtilities.bold() : Typeface.DEFAULT);
                tv.setTextColor(getThemedColor(active ? Theme.key_player_actionBarTitle : Theme.key_player_time));
                tv.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), AndroidUtilities.dp(8));
            }
        }
    }
}
