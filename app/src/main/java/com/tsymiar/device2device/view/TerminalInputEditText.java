package com.tsymiar.device2device.view;

import android.content.Context;
import android.os.SystemClock;
import android.text.Editable;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;

import androidx.annotation.Nullable;
import androidx.appcompat.widget.AppCompatAutoCompleteTextView;

/**
 * 终端输入捕获框：本身不显示也不保存文本，只把软/硬键盘的每一次输入实时转发给 SSH 服务端，
 * 由服务端 PTY 回显到终端输出区。这样才是标准 SSH 终端的「实时输入」体感，
 * 也避免本地输入框与服务端口回显各画一遍导致首字母重复。
 */
public class TerminalInputEditText extends AppCompatAutoCompleteTextView {

    public interface InputSink {
        /** 普通可打印文本（一次可能多个字符，如粘贴/中文候选） */
        void onText(String text);
        /** 退格：删除光标前一个字符 */
        void onBackspace();
        /** 删除键：删除光标后一个字符 */
        void onDeleteForward();
        /** 回车执行 */
        void onEnter();
        /** 方向键等控制序列，参数为标准转义串，如 \u001b[A */
        void onControl(String sequence);
    }

    private InputSink mSink;
    /** 上次触发回车的时间戳：软键盘常把一次回车同时发成 commitText("\n") 和
     *  KeyEvent(ENTER) 两条路径，这里做去重，避免向服务端发两次 \r 导致命令执行两遍 */
    private long mLastEnterMs = 0;
    private static final long ENTER_DEDUPE_MS = 300;

    public TerminalInputEditText(Context context) {
        super(context);
        installEditorActionListener();
    }

    public TerminalInputEditText(Context context, AttributeSet attrs) {
        super(context, attrs);
        installEditorActionListener();
    }

    public void setInputSink(InputSink sink) {
        mSink = sink;
    }

    @Nullable
    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        InputConnection base = super.onCreateInputConnection(outAttrs);
        if (base == null) {
            return null;
        }
        // 只声明「发送」动作：不要加 IME_FLAG_NO_ENTER_ACTION，否则输入法会把回车
        // 变成换行文本 commit 进来，与 KeyEvent(ENTER) 叠加成两次发送
        outAttrs.imeOptions = EditorInfo.IME_ACTION_SEND;
        outAttrs.inputType = EditorInfo.TYPE_CLASS_TEXT | EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS;

        // 单行输入不应收到换行文本；一旦真收到，也由下面的去重逻辑兜住
        outAttrs.initialSelStart = 0;
        outAttrs.initialSelEnd = 0;
        return new TerminalInputConnection(base);
    }

    /** 输入始终不落到本地文本，转发后立即清空，保证本地永不回显 */
    private void keepEmpty() {
        if (length() != 0) {
            setText("");
        }
    }

    /** 统一的回车入口：300ms 内的重复回车意图只发一次，避免命令执行两遍 */
    private void fireEnter() {
        long now = SystemClock.elapsedRealtime();
        if (now - mLastEnterMs < ENTER_DEDUPE_MS) {
            keepEmpty();
            return;
        }
        mLastEnterMs = now;
        if (mSink != null) {
            mSink.onEnter();
        }
        keepEmpty();
    }

    @Override
    protected void onSelectionChanged(int selStart, int selEnd) {
        super.onSelectionChanged(selStart, selEnd);
        keepEmpty();
    }

    /**
     * 软键盘「发送」键：实时终端下本地输入框始终为空，命令已逐字透传给服务端，
     * 但输入法不会为「发送」动作提交换行文本。这里把该动作兜底成一次回车，
     * 与物理回车、悬浮发送键共用同一个去重入口，保证无输入时点发送也能执行/换行。
     */
    private void installEditorActionListener() {
        setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || actionId == EditorInfo.IME_ACTION_DONE) {
                fireEnter();
                return true;
            }
            return false;
        });
    }

    private final class TerminalInputConnection extends InputConnectionWrapper {
        TerminalInputConnection(InputConnection target) {
            super(target, true);
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            if (mSink != null && text != null && text.length() > 0) {
                String s = text.toString();
                int newlines = 0;
                for (int i = 0; i < s.length(); i++) {
                    char c = s.charAt(i);
                    if (c == '\n' || c == '\r') {
                        newlines++;
                    }
                }
                if (newlines == 0) {
                    mSink.onText(s);
                } else {
                    // 统计末尾连续的换行符数量，以及中间是否还有换行
                    int contentEnd = s.length();
                    while (contentEnd > 0
                            && (s.charAt(contentEnd - 1) == '\n'
                            || s.charAt(contentEnd - 1) == '\r')) {
                        contentEnd--;
                    }
                    int trailing = s.length() - contentEnd;
                    int inner = 0;
                    for (int i = 0; i < contentEnd; i++) {
                        char c = s.charAt(i);
                        if (c == '\n' || c == '\r') {
                            inner++;
                        }
                    }
                    if (inner == 0 && trailing == 1) {
                        // 单行正文 + 行尾一个换行：输入法把回车当文本提交，转成一次回车
                        if (contentEnd > 0) {
                            mSink.onText(s.substring(0, contentEnd));
                        }
                        fireEnter();
                    } else {
                        // 多行粘贴：保留换行原样透传，由服务端逐行执行
                        mSink.onText(s);
                    }
                }
            }
            keepEmpty();
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            // 中文等输入法候选过程不逐字发送，等 commitText 一次性提交
            return true;
        }

        @Override
        public boolean finishComposingText() {
            // 候选结束时若输入法没有走 commitText，也把当前 composing 文本提交一次
            Editable cur = getEditableText();
            if (mSink != null && cur != null && cur.length() > 0) {
                mSink.onText(cur.toString());
            }
            keepEmpty();
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            if (mSink != null) {
                for (int i = 0; i < beforeLength; i++) {
                    mSink.onBackspace();
                }
                for (int i = 0; i < afterLength; i++) {
                    mSink.onDeleteForward();
                }
            }
            keepEmpty();
            return true;
        }

        @Override
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            return deleteSurroundingText(beforeLength, afterLength);
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && mSink != null) {
                switch (event.getKeyCode()) {
                    case KeyEvent.KEYCODE_DEL:
                        mSink.onBackspace();
                        keepEmpty();
                        return true;
                    case KeyEvent.KEYCODE_FORWARD_DEL:
                        mSink.onDeleteForward();
                        keepEmpty();
                        return true;
                    case KeyEvent.KEYCODE_ENTER:
                    case KeyEvent.KEYCODE_NUMPAD_ENTER:
                        // 走统一入口去重：软键盘可能同时以文本换行提交了一次回车
                        fireEnter();
                        return true;
                    case KeyEvent.KEYCODE_TAB:
                        mSink.onControl("\t");
                        keepEmpty();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        mSink.onControl("\u001b[A");
                        keepEmpty();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        mSink.onControl("\u001b[B");
                        keepEmpty();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        mSink.onControl("\u001b[D");
                        keepEmpty();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        mSink.onControl("\u001b[C");
                        keepEmpty();
                        return true;
                    default:
                        break;
                }
            }
            keepEmpty();
            return super.sendKeyEvent(event);
        }
    }
}
