package com.live2d.demo.chat;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.util.List;

/**
 * 💬 대화 목록 화면: 여러 대화를 보고(제목·내용 검색), 새로 만들고, 이름을 바꾸고, 지우고, 이어서 대화한다.
 * 대화 내용 보기에서는 올린 파일을 미리보기로 열 수 있다. 모든 뷰를 코드로 만든다(레이아웃 xml 없음).
 */
public class ConversationsDialog {
    public interface OnChanged { void run(); }

    private final Activity act;
    private final ChatController chat;
    private final OnChanged onChanged;
    private Dialog dlg;
    private LinearLayout list;
    private TextView title, sub;
    private LinearLayout body;
    private String selected;
    private EditText query;

    public ConversationsDialog(Activity act, ChatController chat, OnChanged onChanged) {
        this.act = act; this.chat = chat; this.onChanged = onChanged;
    }

    private int dp(int v) { return (int) (v * act.getResources().getDisplayMetrics().density + 0.5f); }

    private static GradientDrawable round(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color); g.setCornerRadius(radius);
        return g;
    }

    private Button button(String text, int bg) {
        Button b = new Button(act);
        b.setText(text); b.setAllCaps(false); b.setTextColor(Color.WHITE);
        b.setBackground(round(bg, dp(10)));
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        return b;
    }

    public void show() {
        selected = chat.currentConversationId();
        dlg = new Dialog(act, android.R.style.Theme_DeviceDefault_NoActionBar);
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF161926);

        // 위 막대: 제목 + 닫기
        LinearLayout top = new LinearLayout(act);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(14), dp(12), dp(8), dp(8));
        TextView h = new TextView(act);
        h.setText("대화"); h.setTextColor(Color.WHITE); h.setTextSize(20f); h.setTypeface(null, android.graphics.Typeface.BOLD);
        top.addView(h, new LinearLayout.LayoutParams(0, -2, 1f));
        Button close = button("닫기", 0xFF39406A);
        close.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { dlg.dismiss(); } });
        top.addView(close);
        root.addView(top);

        // 새 대화 + 검색
        LinearLayout tools = new LinearLayout(act);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setPadding(dp(12), 0, dp(12), dp(6));
        Button nb = button("＋ 새 대화", 0xFF3F7DFF);
        nb.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (chat.newConversation()) { onChanged.run(); dlg.dismiss(); }
        } });
        tools.addView(nb);
        query = new EditText(act);
        query.setHint("검색 (제목·내용)"); query.setHintTextColor(0xFF8A90A8); query.setTextColor(Color.WHITE);
        query.setSingleLine(true); query.setBackground(round(0x33FFFFFF, dp(10)));
        query.setPadding(dp(12), dp(6), dp(12), dp(6));
        LinearLayout.LayoutParams ql = new LinearLayout.LayoutParams(0, -2, 1f);
        ql.leftMargin = dp(8);
        tools.addView(query, ql);
        root.addView(tools);
        query.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { }
            public void afterTextChanged(Editable e) { refresh(); }
        });

        // 목록(위) + 내용(아래)
        ScrollView ls = new ScrollView(act);
        list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        ls.addView(list);
        root.addView(ls, new LinearLayout.LayoutParams(-1, 0, 4f));

        title = new TextView(act);
        title.setTextColor(Color.WHITE); title.setTextSize(16f); title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setPadding(dp(14), dp(10), dp(14), 0);
        root.addView(title);
        sub = new TextView(act);
        sub.setTextColor(0xFF8A90A8); sub.setTextSize(12f);
        sub.setPadding(dp(14), 0, dp(14), dp(4));
        root.addView(sub);
        ScrollView bs = new ScrollView(act);
        body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(10), dp(4), dp(10), dp(4));
        bs.addView(body);
        root.addView(bs, new LinearLayout.LayoutParams(-1, 0, 5f));

        // 아래 버튼
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(12), dp(6), dp(12), dp(12));
        Button open = button("이 대화 이어서 하기", 0xFF3F7DFF);
        Button ren = button("이름 변경", 0xFF39406A);
        Button del = button("삭제", 0xFF8B2F3A);
        open.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { openSelected(); } });
        ren.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { rename(); } });
        del.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { delete(); } });
        row.addView(open, new LinearLayout.LayoutParams(0, -2, 2f));
        LinearLayout.LayoutParams m = new LinearLayout.LayoutParams(0, -2, 1f); m.leftMargin = dp(6);
        row.addView(ren, m);
        LinearLayout.LayoutParams m2 = new LinearLayout.LayoutParams(0, -2, 1f); m2.leftMargin = dp(6);
        row.addView(del, m2);
        root.addView(row);

        dlg.setContentView(root);
        // 키보드가 올라오면 이 창을 줄여서 검색창·아래 버튼이 키보드에 가려지지 않게 한다(이 창은 시스템바를 숨기지 않아 adjustResize 가 정상 동작한다).
        if (dlg.getWindow() != null) {
            dlg.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
            dlg.getWindow().setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT);
        }
        refresh();
        showContent(selected);
        dlg.show();
    }

    private void refresh() {
        list.removeAllViews();
        List<ConversationManager.Item> items = chat.conversations(query == null ? "" : query.getText().toString());
        String cur = chat.currentConversationId();
        if (items.isEmpty()) {
            TextView e = new TextView(act);
            e.setText("검색 결과가 없어요."); e.setTextColor(0xFF8A90A8); e.setPadding(dp(16), dp(16), dp(16), dp(16));
            list.addView(e);
            return;
        }
        for (final ConversationManager.Item it : items) {
            TextView t = new TextView(act);
            boolean isCur = it.id.equals(cur), isSel = it.id.equals(selected);
            t.setText((isCur ? "● " : "   ") + it.title + "\n     " + it.updated + " · " + it.count + "개");
            t.setTextColor(isSel ? Color.WHITE : 0xFFC8CCE0); t.setTextSize(14f);
            t.setBackground(round(isSel ? 0xFF39406A : 0x00000000, dp(10)));
            t.setPadding(dp(14), dp(10), dp(14), dp(10));
            t.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { selected = it.id; refresh(); showContent(it.id); } });
            t.setOnLongClickListener(new View.OnLongClickListener() { public boolean onLongClick(View v) { selected = it.id; refresh(); showContent(it.id); delete(); return true; } });
            list.addView(t, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private void showContent(String id) {
        body.removeAllViews();
        ConversationManager.Item it = null;
        for (ConversationManager.Item x : chat.conversations("")) if (x.id.equals(id)) it = x;
        if (it == null) { title.setText(""); sub.setText(""); return; }
        title.setText(it.title);
        sub.setText("최근 " + it.updated + " · 메시지 " + it.count + "개" + (id.equals(chat.currentConversationId()) ? "  ·  지금 대화 중" : ""));
        List<GeminiClient.Message> msgs = chat.messagesOf(id);
        if (msgs.isEmpty()) {
            TextView e = new TextView(act);
            e.setText("아직 주고받은 말이 없어요."); e.setTextColor(0xFF8A90A8); e.setPadding(dp(8), dp(12), dp(8), dp(12));
            body.addView(e);
            return;
        }
        for (GeminiClient.Message m : msgs) {
            boolean user = m.role.equals("user");
            LinearLayout box = new LinearLayout(act);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackground(round(user ? 0xFF2B3A67 : 0xFF232739, dp(12)));
            box.setPadding(dp(12), dp(8), dp(12), dp(8));
            TextView who = new TextView(act);
            who.setText(user ? "나" : "AI"); who.setTextColor(user ? 0xFF9FC2FF : 0xFFB9A3FF); who.setTextSize(11f);
            box.addView(who);
            if (m.text != null && !m.text.trim().isEmpty()) {
                TextView t = new TextView(act);
                t.setText(StreamParser.stripTags(m.text).trim()); t.setTextColor(Color.WHITE); t.setTextSize(14f);
                t.setTextIsSelectable(true);
                box.addView(t);
            }
            if (!m.atts.isEmpty()) {
                LinearLayout chips = new LinearLayout(act);
                chips.setOrientation(LinearLayout.HORIZONTAL);
                chips.setPadding(0, dp(6), 0, 0);
                android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(act);
                hs.addView(chips);
                for (JSONObject a : m.atts) chips.addView(chip(a, id));
                box.addView(hs);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(6);
            body.addView(box, lp);
        }
    }

    /** 올린 파일 하나의 작은 카드(썸네일+이름). 누르면 미리보기. */
    View chip(final JSONObject att, final String convId) {
        LinearLayout c = new LinearLayout(act);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.setPadding(dp(6), dp(6), dp(6), dp(6));
        c.setBackground(round(0x33FFFFFF, dp(8)));
        ImageView iv = new ImageView(act);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        File t = chat.thumbnail(att, convId);
        Bitmap bm = t == null ? null : BitmapFactory.decodeFile(t.getAbsolutePath());
        if (bm != null) iv.setImageBitmap(bm);
        else iv.setBackgroundColor(0xFF4A6FA5);
        c.addView(iv, new LinearLayout.LayoutParams(dp(64), dp(64)));
        TextView n = new TextView(act);
        String nm = att.optString("name");
        n.setText(nm.length() > 12 ? nm.substring(0, 11) + "…" : nm); n.setTextColor(0xFFDDE1F0); n.setTextSize(10f);
        n.setMaxLines(1);
        c.addView(n);
        c.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { preview(act, att); } });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = dp(6);
        c.setLayoutParams(lp);
        return c;
    }

    // ---------------------------------------------------------------- 동작
    private void openSelected() {
        if (selected == null) return;
        if (selected.equals(chat.currentConversationId())) { dlg.dismiss(); return; }
        if (chat.switchConversation(selected)) { onChanged.run(); dlg.dismiss(); }
    }

    private void rename() {
        if (selected == null) return;
        final EditText e = new EditText(act);
        e.setText(title.getText()); e.setSelectAllOnFocus(true); e.setSingleLine(true);
        new AlertDialog.Builder(act).setTitle("대화 이름 변경").setView(e)
                .setPositiveButton("저장", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    chat.renameConversation(selected, e.getText().toString());
                    refresh(); showContent(selected);
                } }).setNegativeButton("취소", null).show();
    }

    private void delete() {
        if (selected == null) return;
        final String id = selected;
        new AlertDialog.Builder(act).setTitle("대화 삭제")
                .setMessage("'" + title.getText() + "' 대화와 올린 파일이 모두 지워져요. 되돌릴 수 없어요.")
                .setPositiveButton("삭제", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    boolean wasCur = id.equals(chat.currentConversationId());
                    if (chat.deleteConversation(id)) {
                        selected = chat.currentConversationId();
                        if (wasCur) onChanged.run();
                        refresh(); showContent(selected);
                    }
                } }).setNegativeButton("취소", null).show();
    }

    // ---------------------------------------------------------------- 미리보기 (이미지·글·소리·영상·그 밖)
    public static void preview(final Activity act, final JSONObject att) {
        final File f = new File(att.optString("path"));
        String name = att.optString("name", f.getName());
        String kind = att.optString("kind", FileReader.kindOf(name));
        if (!f.isFile()) { Toast.makeText(act, "파일이 지워져서 볼 수 없어요.", Toast.LENGTH_SHORT).show(); return; }
        int pad = (int) (12 * act.getResources().getDisplayMetrics().density);
        AlertDialog.Builder b = new AlertDialog.Builder(act).setTitle(name + "  (" + FileReader.humanSize(f.length()) + ")");
        if (kind.equals("image")) {
            ImageView iv = new ImageView(act);
            iv.setAdjustViewBounds(true);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true; BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int s = 1; while (Math.max(o.outWidth, o.outHeight) / (s * 2) >= 1600) s *= 2;
            o = new BitmapFactory.Options(); o.inSampleSize = s;
            Bitmap bm = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (bm != null) iv.setImageBitmap(bm);
            iv.setPadding(pad, pad, pad, pad);
            b.setView(iv);
        } else if (kind.equals("file") && !FileReader.ext(name).equals("pdf")) {
            ScrollView sv = new ScrollView(act);
            TextView tv = new TextView(act);
            tv.setText(FileReader.read(f, 0, 6000)); tv.setTextIsSelectable(true); tv.setTextSize(13f);
            tv.setPadding(pad, pad, pad, pad);
            sv.addView(tv);
            b.setView(sv);
        } else {
            b.setMessage("이 파일(" + kind + ")은 아래 '열기'로 폰의 다른 앱에서 볼 수 있어요.");
        }
        b.setPositiveButton("열기", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { openExternally(act, f); } });
        b.setNegativeButton("닫기", null);
        b.show();
    }

    static void openExternally(Activity act, File f) {
        try {
            android.net.Uri uri = AttachmentProvider.uriFor(act, f);
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW);
            i.setDataAndType(uri, FileReader.mimeOf(f.getName()));
            i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            act.startActivity(android.content.Intent.createChooser(i, "열기"));
        } catch (Exception e) {
            Toast.makeText(act, "열 수 있는 앱이 없어요.", Toast.LENGTH_SHORT).show();
        }
    }
}
