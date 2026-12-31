package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;

/**
 * Renderer of a {@link TerminalEmulator} into a {@link Canvas}.
 * <p/>
 * Saves font metrics, so needs to be recreated each time the typeface or font size changes.
 */
public final class TerminalRenderer {

    final int mTextSize;
    final Typeface mTypeface;
    private final Paint mTextPaint = new Paint();

    /** The width of a single mono spaced character obtained by {@link Paint#measureText(String)} on a single 'X'. */
    final float mFontWidth;
    /** The {@link Paint#getFontSpacing()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    final int mFontLineSpacing;
    /** The {@link Paint#ascent()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    private final int mFontAscent;
    /** The {@link #mFontLineSpacing} + {@link #mFontAscent}. */
    final int mFontLineSpacingAndAscent;

    private final float[] asciiMeasures = new float[127];

    public TerminalRenderer(int textSize, Typeface typeface) {
        mTextSize = textSize;
        mTypeface = typeface;

        mTextPaint.setTypeface(typeface);
        mTextPaint.setAntiAlias(true);
        mTextPaint.setTextSize(textSize);

        mFontLineSpacing = (int) Math.ceil(mTextPaint.getFontSpacing());
        mFontAscent = (int) Math.ceil(mTextPaint.ascent());
        mFontLineSpacingAndAscent = mFontLineSpacing + mFontAscent;
        mFontWidth = mTextPaint.measureText("X");

        StringBuilder sb = new StringBuilder(" ");
        for (int i = 0; i < asciiMeasures.length; i++) {
            sb.setCharAt(0, (char) i);
            asciiMeasures[i] = mTextPaint.measureText(sb, 0, 1);
        }
    }

    /** Render the terminal to a canvas with at a specified row scroll, and an optional rectangular selection. */
    public final void render(TerminalEmulator mEmulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2) {
        final boolean reverseVideo = mEmulator.isReverseVideo();
        final int endRow = topRow + mEmulator.mRows;
        final int columns = mEmulator.mColumns;
        final int cursorCol = mEmulator.getCursorCol();
        final int cursorRow = mEmulator.getCursorRow();
        final boolean cursorVisible = mEmulator.shouldCursorBeVisible();
        final TerminalBuffer screen = mEmulator.getScreen();
        final int[] palette = mEmulator.mColors.mCurrentColors;
        final int cursorShape = mEmulator.getCursorStyle();

        if (reverseVideo)
            canvas.drawColor(palette[TextStyle.COLOR_INDEX_FOREGROUND], PorterDuff.Mode.SRC);

        float heightOffset = mFontLineSpacingAndAscent;
        for (int row = topRow; row < endRow; row++) {
            heightOffset += mFontLineSpacing;

            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1, selx2 = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                if (row == selectionY1) selx1 = selectionX1;
                selx2 = (row == selectionY2) ? selectionX2 : mEmulator.mColumns;
            }

            TerminalRow lineObject = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));
            final char[] line = lineObject.mText;
            final int charsUsedInLine = lineObject.getSpaceUsed();

            long lastRunStyle = 0;
            boolean lastRunInsideCursor = false;
            boolean lastRunInsideSelection = false;
            boolean lastRunArabic = false;
            int lastRunStartColumn = -1;
            int lastRunStartIndex = 0;
            boolean lastRunFontWidthMismatch = false;
            int currentCharIndex = 0;
            float measuredWidthForRun = 0.f;

            for (int column = 0; column < columns; ) {
                if (currentCharIndex >= charsUsedInLine) break;
                final char charAtIndex = line[currentCharIndex];
                final boolean charIsHighsurrogate = Character.isHighSurrogate(charAtIndex);
                final int charsForCodePoint = charIsHighsurrogate ? 2 : 1;
                final int codePoint = charIsHighsurrogate ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1]) : charAtIndex;
                final long style = lineObject.getStyle(column);
                if (TextStyle.isTerminalBitmap(style)) {
                    Bitmap bitmap = mEmulator.getScreen().getSixelBitmap(style);
                    if (bitmap != null) {
                        float left = column * mFontWidth;
                        float top = heightOffset - mFontLineSpacing;
                        Rect bitmapSrcRect = mEmulator.getScreen().getSixelRect(style);
                        RectF bitmapDestRect = new RectF(left, top, left + mFontWidth, top + mFontLineSpacing);
                        canvas.drawBitmap(bitmap, bitmapSrcRect, bitmapDestRect, null);
                    }
                    column += 1;
                    measuredWidthForRun = 0.f;
                    lastRunStyle = 0;
                    lastRunInsideCursor = false;
                    lastRunInsideSelection = false;
                    lastRunArabic = false;
                    lastRunStartColumn = column;
                    lastRunStartIndex = currentCharIndex + charsForCodePoint;
                    lastRunFontWidthMismatch = false;
                    currentCharIndex += charsForCodePoint;
                    continue;
                }
                final int codePointWcWidth = WcWidth.width(codePoint);
                final boolean insideCursor = (cursorX == column || (codePointWcWidth == 2 && cursorX == column + 1));
                final boolean insideSelection = column >= selx1 && column <= selx2;
                boolean arabic = isArabic(codePoint);
                if (codePoint == ' ' && lastRunArabic) {
                    int next = currentCharIndex;
                    while (next < charsUsedInLine && line[next] == ' ') next++;
                    arabic = next < charsUsedInLine && isArabicAt(line, next, charsUsedInLine);
                }

                // Check if the measured text width for this code point is not the same as that expected by wcwidth().
                // This could happen for some fonts which are not truly monospace, or for more exotic characters such as
                // smileys which android font renders as wide.
                // If this is detected, we draw this code point scaled to match what wcwidth() expects.
                final float measuredCodePointWidth = (codePoint < asciiMeasures.length) ? asciiMeasures[codePoint] : mTextPaint.measureText(line,
                    currentCharIndex, charsForCodePoint);
                final boolean fontWidthMismatch = Math.abs(measuredCodePointWidth / mFontWidth - codePointWcWidth) > 0.01;

                // Keep contiguous Arabic runs together across cursor and selection boundaries so ligatures and shaping do not break.
                final boolean cursorBreaksRun = !arabic && !lastRunArabic && (insideCursor != lastRunInsideCursor);
                final boolean selectionBreaksRun = !arabic && !lastRunArabic && (insideSelection != lastRunInsideSelection);

                if (style != lastRunStyle || cursorBreaksRun || selectionBreaksRun
                    || arabic != lastRunArabic || (!arabic && (fontWidthMismatch || lastRunFontWidthMismatch))) {
                    if (column == 0 || column == lastRunStartColumn) {
                        // Skip first column as there is nothing to draw, just record the current style.
                    } else {
                        final int columnWidthSinceLastRun = column - lastRunStartColumn;
                        final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                        int cursorColor = (!lastRunArabic && lastRunInsideCursor) ? mEmulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] : 0;
                        boolean invertCursorTextColor = false;
                        if (!lastRunArabic && lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                            invertCursorTextColor = true;
                        }
                        drawTextRun(canvas, line, charsUsedInLine, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun,
                            lastRunStartIndex, charsSinceLastRun, measuredWidthForRun,
                            cursorColor, cursorShape, lastRunStyle,
                            reverseVideo || invertCursorTextColor || (!lastRunArabic && lastRunInsideSelection),
                            lastRunArabic ? cursorX : -1,
                            lastRunArabic ? mEmulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] : 0,
                            lastRunArabic ? selx1 : -1,
                            lastRunArabic ? selx2 : -1);
                    }
                    measuredWidthForRun = 0.f;
                    lastRunStyle = style;
                    lastRunInsideCursor = insideCursor;
                    lastRunInsideSelection = insideSelection;
                    lastRunArabic = arabic;
                    lastRunStartColumn = column;
                    lastRunStartIndex = currentCharIndex;
                    lastRunFontWidthMismatch = fontWidthMismatch;
                }
                measuredWidthForRun += measuredCodePointWidth;
                column += codePointWcWidth;
                currentCharIndex += charsForCodePoint;
                while (currentCharIndex < charsUsedInLine && WcWidth.width(line, currentCharIndex) <= 0) {
                    // Eat combining chars so that they are treated as part of the last non-combining code point,
                    // instead of e.g. being considered inside the cursor in the next run.
                    currentCharIndex += Character.isHighSurrogate(line[currentCharIndex]) ? 2 : 1;
                }
            }

            if (lastRunStartColumn >= 0 && lastRunStartColumn < columns && currentCharIndex > lastRunStartIndex) {
                final int columnWidthSinceLastRun = columns - lastRunStartColumn;
                final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                int cursorColor = (!lastRunArabic && lastRunInsideCursor) ? mEmulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] : 0;
                boolean invertCursorTextColor = false;
                if (!lastRunArabic && lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                    invertCursorTextColor = true;
                }
                drawTextRun(canvas, line, charsUsedInLine, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun, lastRunStartIndex, charsSinceLastRun,
                    measuredWidthForRun, cursorColor, cursorShape, lastRunStyle,
                    reverseVideo || invertCursorTextColor || (!lastRunArabic && lastRunInsideSelection),
                    lastRunArabic ? cursorX : -1,
                    lastRunArabic ? mEmulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] : 0,
                    lastRunArabic ? selx1 : -1,
                    lastRunArabic ? selx2 : -1);
            }
        }
    }

    private static boolean isArabic(int c) {
        return (c >= 0x0600 && c <= 0x06FF)
            || (c >= 0x0750 && c <= 0x077F)
            || (c >= 0x0870 && c <= 0x08FF)
            || (c >= 0xFB50 && c <= 0xFDFF)
            || (c >= 0xFE70 && c <= 0xFEFC);
    }

    private static boolean isArabicAt(char[] text, int index, int limit) {
        if (index < 0 || index >= limit) return false;
        char c = text[index];
        int cp = (Character.isHighSurrogate(c) && index + 1 < limit)
            ? Character.toCodePoint(c, text[index + 1])
            : c;
        return isArabic(cp);
    }

    private void drawTextRun(Canvas canvas, char[] text, int charsUsedInLine, int[] palette, float y, int startColumn, int runWidthColumns,
                             int startCharIndex, int runWidthChars, float mes, int cursor, int cursorStyle,
                             long textStyle, boolean reverseVideo,
                             int rtlCursorX, int rtlCursorColor, int rtlSelX1, int rtlSelX2) {
        int foreColor = TextStyle.decodeForeColor(textStyle);
        final int effect = TextStyle.decodeEffect(textStyle);
        int backColor = TextStyle.decodeBackColor(textStyle);
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;

        if ((foreColor & 0xff000000) != 0xff000000) {
            // Let bold have bright colors if applicable (one of the first 8):
            if (bold && foreColor >= 0 && foreColor < 8) foreColor += 8;
            foreColor = palette[foreColor];
        }

        if ((backColor & 0xff000000) != 0xff000000) {
            backColor = palette[backColor];
        }

        // Reverse video here if _one and only one_ of the reverse flags are set:
        final boolean reverseVideoHere = reverseVideo ^ (effect & (TextStyle.CHARACTER_ATTRIBUTE_INVERSE)) != 0;
        if (reverseVideoHere) {
            int tmp = foreColor;
            foreColor = backColor;
            backColor = tmp;
        }

        boolean rtl = false;
        final int runEndCharIndex = Math.min(startCharIndex + runWidthChars, charsUsedInLine);
        for (int i = startCharIndex; i < runEndCharIndex; ) {
            char c = text[i];
            int cp = (Character.isHighSurrogate(c) && i + 1 < runEndCharIndex) ? Character.toCodePoint(c, text[i + 1]) : c;
            if (isArabic(cp)) {
                rtl = true;
                break;
            }
            i += Character.charCount(cp);
        }

        float unscaledLeft = startColumn * mFontWidth;
        float unscaledRight = unscaledLeft + runWidthColumns * mFontWidth;
        float cellTop = y - mFontLineSpacingAndAscent + mFontAscent;

        if (backColor != palette[TextStyle.COLOR_INDEX_BACKGROUND]) {
            // Only draw non-default background across the run.
            mTextPaint.setColor(backColor);
            canvas.drawRect(unscaledLeft, cellTop, unscaledRight, y, mTextPaint);
        }

        if (rtl && rtlSelX1 >= 0 && rtlSelX2 >= rtlSelX1) {
            mTextPaint.setColor(foreColor);
            for (int col = startColumn; col < startColumn + runWidthColumns; col++) {
                if (col >= rtlSelX1 && col <= rtlSelX2) {
                    int visualCol = startColumn + runWidthColumns - 1 - (col - startColumn);
                    float cLeft = visualCol * mFontWidth;
                    canvas.drawRect(cLeft, cellTop, cLeft + mFontWidth, y, mTextPaint);
                }
            }
        }

        if (!rtl && cursor != 0) {
            mTextPaint.setColor(cursor);
            float cursorHeight = mFontLineSpacingAndAscent - mFontAscent;
            float cRight = unscaledRight;
            if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) cursorHeight /= 4.f;
            else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) cRight -= (((unscaledRight - unscaledLeft) * 3) / 4.f);
            canvas.drawRect(unscaledLeft, y - cursorHeight, cRight, y, mTextPaint);
        } else if (rtl && rtlCursorColor != 0 && rtlCursorX >= startColumn && rtlCursorX < startColumn + runWidthColumns) {
            int visualCursorCol = startColumn + runWidthColumns - 1 - (rtlCursorX - startColumn);
            float cLeft = visualCursorCol * mFontWidth;
            float cRight = cLeft + mFontWidth;
            mTextPaint.setColor(rtlCursorColor);
            float cursorHeight = mFontLineSpacingAndAscent - mFontAscent;
            if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) cursorHeight /= 4.f;
            else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) cRight -= (((cRight - cLeft) * 3) / 4.f);
            canvas.drawRect(cLeft, y - cursorHeight, cRight, y, mTextPaint);
        }

        mTextPaint.setFakeBoldText(bold);
        mTextPaint.setUnderlineText(underline);
        mTextPaint.setTextSkewX(italic ? -0.35f : 0.f);
        mTextPaint.setStrikeThruText(strikeThrough);

        if (rtl) {
            mes = mTextPaint.measureText(text, startCharIndex, runWidthChars);
        }

        float left = unscaledLeft;
        mes = mes / mFontWidth;
        final boolean needsScale = mes > 0.f && runWidthColumns > 0 && Math.abs(mes - runWidthColumns) > 0.01;
        if (needsScale) {
            left *= mes / runWidthColumns;
        }

        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) == 0) {
            if (dim) {
                int red = (0xFF & (foreColor >> 16));
                int green = (0xFF & (foreColor >> 8));
                int blue = (0xFF & foreColor);
                // Dim color handling used by libvte which in turn took it from xterm
                // (https://bug735245.bugzilla-attachments.gnome.org/attachment.cgi?id=284267):
                red = red * 2 / 3;
                green = green * 2 / 3;
                blue = blue * 2 / 3;
                foreColor = 0xFF000000 + (red << 16) + (green << 8) + blue;
            }

            int contextStart = startCharIndex;
            int contextEnd = runEndCharIndex;
            if (rtl) {
                while (contextStart > 0 && (isArabicAt(text, contextStart - 1, charsUsedInLine) || WcWidth.width(text[contextStart - 1]) <= 0)) {
                    contextStart--;
                }
                while (contextEnd < charsUsedInLine && (isArabicAt(text, contextEnd, charsUsedInLine) || WcWidth.width(text[contextEnd]) <= 0)) {
                    contextEnd++;
                }
            }
            final int contextCount = contextEnd - contextStart;

            if (needsScale) {
                canvas.save();
                canvas.scale(runWidthColumns / mes, 1.f);
            }
            mTextPaint.setColor(foreColor);
            // The text alignment is the default Paint.Align.LEFT.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                canvas.drawTextRun(text, startCharIndex, runWidthChars, contextStart, contextCount, left, y - mFontLineSpacingAndAscent, rtl, mTextPaint);
            } else {
                canvas.drawText(text, startCharIndex, runWidthChars, left, y - mFontLineSpacingAndAscent, mTextPaint);
            }
            if (needsScale) {
                canvas.restore();
            }

            // Re-draw inverted text inside RTL selection / block cursor cells without breaking Arabic shaping.
            if (rtl && ((rtlSelX1 >= 0 && rtlSelX2 >= rtlSelX1)
                || (rtlCursorColor != 0 && cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK && rtlCursorX >= startColumn && rtlCursorX < startColumn + runWidthColumns))) {
                for (int col = startColumn; col < startColumn + runWidthColumns; col++) {
                    boolean isSelCell = rtlSelX1 >= 0 && col >= rtlSelX1 && col <= rtlSelX2;
                    boolean isBlockCursorCell = rtlCursorColor != 0 && cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK && col == rtlCursorX;
                    if (!isSelCell && !isBlockCursorCell) continue;

                    int visualCol = startColumn + runWidthColumns - 1 - (col - startColumn);
                    float cLeft = visualCol * mFontWidth;
                    canvas.save();
                    canvas.clipRect(cLeft, cellTop, cLeft + mFontWidth, y);
                    if (needsScale) {
                        canvas.scale(runWidthColumns / mes, 1.f);
                    }
                    mTextPaint.setColor(backColor);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        canvas.drawTextRun(text, startCharIndex, runWidthChars, contextStart, contextCount, left, y - mFontLineSpacingAndAscent, true, mTextPaint);
                    } else {
                        canvas.drawText(text, startCharIndex, runWidthChars, left, y - mFontLineSpacingAndAscent, mTextPaint);
                    }
                    canvas.restore();
                }
            }
        }
    }

    public float getFontWidth() {
        return mFontWidth;
    }

    public int getFontLineSpacing() {
        return mFontLineSpacing;
    }
}
