package com.hippo.webtran10;

import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.BackgroundColorSpan;
import android.text.style.QuoteSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;

/** 极简 Markdown → Spannable：# 标题、**粗**、*斜*、`代码`、~~删~~、> 引用、换行。 */
public final class MdText {

    public static CharSequence render(String src) {
        if (src == null || src.isEmpty()) return "";
        SpannableString out = new SpannableString(src);
        int n = src.length();
        int i = 0;
        boolean lineStart = true;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\n') { lineStart = true; i++; continue; }
            if (lineStart && c == '#' && i + 1 < n && src.charAt(i + 1) == ' ') {
                int end = src.indexOf('\n', i);
                if (end < 0) end = n;
                out.setSpan(new RelativeSizeSpan(1.35f), i, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), i, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i = end;
                lineStart = true;
                continue;
            }
            if (lineStart && c == '>' && i + 1 < n && src.charAt(i + 1) == ' ') {
                int end = src.indexOf('\n', i);
                if (end < 0) end = n;
                out.setSpan(new QuoteSpan(), i, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i = end;
                continue;
            }
            if (c == '`') {
                int e = src.indexOf('`', i + 1);
                if (e > 0) {
                    out.setSpan(new TypefaceSpan("monospace"), i, e + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    out.setSpan(new BackgroundColorSpan(0x22888888), i, e + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = e + 1;
                    continue;
                }
            }
            if (c == '~' && i + 1 < n && src.charAt(i + 1) == '~') {
                int e = src.indexOf("~~", i + 2);
                if (e > 0) {
                    out.setSpan(new StrikethroughSpan(), i, e + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = e + 2;
                    continue;
                }
            }
            if (c == '*' && i + 1 < n && src.charAt(i + 1) == '*') {
                int e = src.indexOf("**", i + 2);
                if (e > 0) {
                    out.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), i, e + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = e + 2;
                    continue;
                }
            }
            if (c == '*') {
                int e = src.indexOf('*', i + 1);
                if (e > 0 && e != i + 1) {
                    out.setSpan(new StyleSpan(android.graphics.Typeface.ITALIC), i, e + 1,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = e + 1;
                    continue;
                }
            }
            lineStart = false;
            i++;
        }
        return out;
    }

    private MdText() { }
}
