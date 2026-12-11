package com.tsymiar.device2device.view;

import android.content.Context;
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

    public TerminalInputEditText(Context context) {
        super(context);
    }

    public TerminalInputEditText(Context context, AttributeSet attrs) {
        super(context, attrs);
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
        // 让输入法知道这是「发送」动作，且不因多行而改回车语义
        outAttrs.imeOptions = EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_ENTER_ACTION;
        outAttrs.inputType = EditorInfo.TYPE_CLASS_TEXT | EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        return new TerminalInputConnection(base);
    }

    /** 输入始终不落到本地文本，转发后立即清空，保证本地永不回显 */
    private void keepEmpty() {
        if (length() != 0) {
            setText("");
        }
    }

    @Override
    protected void onSelectionChanged(int selStart, int selEnd) {
        super.onSelectionChanged(selStart, selEnd);
        keepEmpty();
    }

    private final class TerminalInputConnection extends InputConnectionWrapper {
        TerminalInputConnection(InputConnection target) {
            super(target, true);
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            if (mSink != null && text != null && text.length() > 0) {
                mSink.onText(text.toString());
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
                        mSink.onEnter();
                        keepEmpty();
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
