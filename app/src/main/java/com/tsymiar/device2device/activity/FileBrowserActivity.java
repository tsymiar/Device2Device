package com.tsymiar.device2device.activity;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.view.WindowManager;
import android.view.Window;
import android.view.Gravity;
import android.graphics.drawable.ColorDrawable;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.google.android.material.textfield.TextInputLayout;
import com.tsymiar.device2device.R;
import com.tsymiar.device2device.utils.RemoteFs;
import com.tsymiar.device2device.utils.StorageStore;

import java.io.File;
import org.json.JSONArray;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 文件浏览器（参考 MaterialFiles，只保留「添加存储空间」与「浏览已添加存储空间中的文件」）：
 * 支持 Android/data、Android/obb、SAF 外部存储空间，以及 FTP / SFTP / SMB 网络存储。
 * 点击文件交给系统支持的应用打开；不做新建 / 重命名 / 删除 / 移动等文件管理操作。
 */
public class FileBrowserActivity extends AppCompatActivity {

    private static final String[] CHILD_PROJECTION = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
    };

    private static final String FILE_PROVIDER_AUTHORITY = "com.tsymiar.device2device.fileprovider";

    /** 侧边菜单占屏幕宽度的比例，其余留给主界面 */
    private static final float PANEL_WIDTH_RATIO = 0.65f;

    /** 上次浏览位置（存储 id + 面包屑），退出后再次打开直接回到该目录 */
    private static final String PREF_LAST = "file_browser_last";
    private static final String KEY_LAST_STORAGE = "storage_id";
    private static final String KEY_LAST_PATHS = "paths";
    private static final String KEY_LAST_NAMES = "names";

    private static final Comparator<FileItem> ITEM_COMPARATOR = (a, b) -> {
        if (a.directory != b.directory) return a.directory ? -1 : 1;
        return a.name.compareToIgnoreCase(b.name);
    };

    private static final class Crumb {
        final String path;
        final String name;

        Crumb(String path, String name) {
            this.path = path;
            this.name = name;
        }
    }

    /** 下载进度对话框与其状态 */
    private AlertDialog mDownloadDialog;
    private ProgressBar mDownloadProgress;
    private TextView mDownloadStatus;
    private TextView mDownloadTitle;
    /** 取消标志：后台下载线程每读一块就检查一次 */
    private volatile boolean mDownloadCancelled;
    /** 下载用独立线程池，不占用浏览用的单线程 */
    private final ExecutorService mDownloadExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread t = new Thread(runnable, "fb-download");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean mDownloadRunning;
    private volatile long mDownloadSpeed;
    private long mDownloadStartMs;
    private long mDownloadLastBytes;
    private long mDownloadLastMs;

    private static final class FileItem {
        final String path;
        final String name;
        final String mime;
        final boolean directory;
        final long size;
        final long modified;
        final Uri uri;

        FileItem(String path, String name, String mime, boolean directory,
                 long size, long modified, Uri uri) {
            this.path = path;
            this.name = name;
            this.mime = mime;
            this.directory = directory;
            this.size = size;
            this.modified = modified;
            this.uri = uri;
        }
    }

    private final List<Object> mItems = new ArrayList<>();
    private final List<Crumb> mCrumbs = new ArrayList<>();
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "file-browser-io");
        thread.setUncaughtExceptionHandler((t, error) -> android.util.Log.e(
                "FileBrowserActivity", "Uncaught error in " + t.getName(), error));
        return thread;
    });
    private boolean mAtRoot = true;
    private StorageStore.Entry mCurrentStorage;
    /** 页面已销毁：后台回调与 Toast 都要先看这个，否则会碰到已释放的窗口 */
    private volatile boolean mDestroyed = false;
    /** 已建立的网络存储连接缓存（按 storage.id），浏览期间复用避免每次进目录都重新握手 */
    private final Map<Long, RemoteFs> mFsCache = new HashMap<>();
    private int mLoadGeneration = 0;
    private int mPendingAndroidShortcut = -1;

    private RecyclerView mRecyclerView;
    private TextView mPathText;
    private View mEmptyView;
    private TextView mEmptyText;
    private MaterialButton mAddEmptyButton;
    private FloatingActionButton mFab;
    private BrowserAdapter mAdapter;
    private final ActivityResultLauncher<Uri> mAddStorageLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), this::onTreePicked);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_file_browser);
        applyPanelWindow();
        setTitle(R.string.file_browser_title);

        mRecyclerView = findViewById(R.id.file_list);
        mPathText = findViewById(R.id.path_text);
        mEmptyView = findViewById(R.id.empty_view);
        mEmptyText = findViewById(R.id.empty_text);
        mAddEmptyButton = findViewById(R.id.btn_add_empty);
        mFab = findViewById(R.id.fab_add);
        View close = findViewById(R.id.btn_close);
        if (close != null) {
            close.setOnClickListener(v -> finish());
        }
        // 面板右侧露出的主界面区域：点一下就收起菜单
        View scrim = findViewById(R.id.panel_scrim);
        if (scrim != null) {
            scrim.setOnClickListener(v -> finish());
        }

        mRecyclerView.setLayoutManager(new LinearLayoutManager(this));
        mAdapter = new BrowserAdapter();
        mRecyclerView.setAdapter(mAdapter);
        setupSwipeToRemove();

        View.OnClickListener addListener = v -> showAddStorageDialog();
        mFab.setOnClickListener(addListener);
        mAddEmptyButton.setOnClickListener(addListener);

        if (savedInstanceState != null && !savedInstanceState.getBoolean("at_root", true)) {
            long id = savedInstanceState.getLong("storage_id", -1L);
            StorageStore.Entry entry = findStorage(id);
            List<String> paths = savedInstanceState.getStringArrayList("crumb_paths");
            List<String> names = savedInstanceState.getStringArrayList("crumb_names");
            if (entry != null && paths != null && names != null && paths.size() == names.size()
                    && !paths.isEmpty()) {
                mAtRoot = false;
                mCurrentStorage = entry;
                for (int i = 0; i < paths.size(); i++) {
                    mCrumbs.add(new Crumb(paths.get(i), names.get(i)));
                }
                mFab.setVisibility(View.GONE);
                loadChildren();
                return;
            }
        }
        if (!restoreLastPosition()) {
            showStorageList();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mPendingAndroidShortcut >= 0 && hasAllFilesAccess()) {
            int type = mPendingAndroidShortcut;
            mPendingAndroidShortcut = -1;
            addAndroidShortcut(type);
        }
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        // 下载任务跟着页面一起停：标记取消，关闭连接让阻塞的读尽快返回
        mDownloadCancelled = true;
        dismissDownloadDialog();
        mDownloadExecutor.shutdownNow();
        closeAllFs();
        mExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("at_root", mAtRoot);
        if (!mAtRoot && mCurrentStorage != null) {
            outState.putLong("storage_id", mCurrentStorage.id);
            ArrayList<String> paths = new ArrayList<>();
            ArrayList<String> names = new ArrayList<>();
            for (Crumb crumb : mCrumbs) {
                paths.add(crumb.path);
                names.add(crumb.name);
            }
            outState.putStringArrayList("crumb_paths", paths);
            outState.putStringArrayList("crumb_names", names);
        }
    }

    /** 侧边菜单：整屏透明窗口 + 左侧 65% 面板，右侧空白用来退出 */
    private void applyPanelWindow() {
        Window window = getWindow();
        if (window == null) return;
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        WindowManager.LayoutParams params = window.getAttributes();
        params.width = WindowManager.LayoutParams.MATCH_PARENT;
        params.height = WindowManager.LayoutParams.MATCH_PARENT;
        params.gravity = Gravity.TOP | Gravity.START;
        window.setAttributes(params);
        View body = findViewById(R.id.panel_body);
        if (body != null) {
            ViewGroup.LayoutParams lp = body.getLayoutParams();
            lp.width = (int) (getResources().getDisplayMetrics().widthPixels * PANEL_WIDTH_RATIO);
            body.setLayoutParams(lp);
        }
    }

    /** 页面已不可交互：此时不能再弹 Toast 或改界面 */
    private boolean isUiDead() {
        return mDestroyed || isFinishing() || isDestroyed();
    }

    /** 页面销毁后弹 Toast 会抛 BadTokenException，统一兜住 */
    private void toastSafe(int resId, int duration) {
        toastSafe(getString(resId), duration);
    }

    private void toastSafe(CharSequence text, int duration) {
        if (isUiDead()) return;
        try {
            Toast.makeText(this, text, duration).show();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onBackPressed() {
        if (!mAtRoot) {
            if (mCrumbs.size() > 1) {
                mCrumbs.remove(mCrumbs.size() - 1);
                loadChildren();
            } else {
                showStorageList();
            }
            return;
        }
        super.onBackPressed();
    }

    /** 添加存储空间：与 MaterialFiles 的 AddStorageDialogFragment 选项一致 */
    private void showAddStorageDialog() {
        List<String> labels = new ArrayList<>();
        List<Integer> types = new ArrayList<>();
        labels.add(getString(R.string.file_browser_add_android_data));
        types.add(StorageStore.TYPE_ANDROID_DATA);
        labels.add(getString(R.string.file_browser_add_android_obb));
        types.add(StorageStore.TYPE_ANDROID_OBB);
        labels.add(getString(R.string.file_browser_add_external_storage));
        types.add(StorageStore.TYPE_DOCUMENT_TREE);
        labels.add(getString(R.string.file_browser_add_ftp));
        types.add(StorageStore.TYPE_FTP);
        labels.add(getString(R.string.file_browser_add_sftp));
        types.add(StorageStore.TYPE_SFTP);
        labels.add(getString(R.string.file_browser_add_smb));
        types.add(StorageStore.TYPE_SMB);

        new AlertDialog.Builder(this)
                .setTitle(R.string.file_browser_add_storage)
                .setItems(labels.toArray(new String[0]),
                        (dialog, which) -> onAddStorageTypeSelected(types.get(which)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void onAddStorageTypeSelected(int type) {
        if (type == StorageStore.TYPE_ANDROID_DATA || type == StorageStore.TYPE_ANDROID_OBB) {
            addAndroidShortcut(type);
        } else if (type == StorageStore.TYPE_DOCUMENT_TREE) {
            mAddStorageLauncher.launch(null);
        } else {
            showNetworkStorageForm(type, null);
        }
    }

    private boolean hasAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return true;
    }

    /** Android 11+ 的 Android/data、Android/obb 需在系统设置中开启「所有文件访问权限」 */
    private void addAndroidShortcut(int type) {
        if (!hasAllFilesAccess()) {
            mPendingAndroidShortcut = type;
            new AlertDialog.Builder(this)
                    .setTitle(R.string.file_browser_all_files_title)
                    .setMessage(R.string.file_browser_all_files_message)
                    .setPositiveButton(R.string.file_browser_go_settings, (dialog, which) -> {
                        try {
                            Intent intent = new Intent(
                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                            intent.setData(Uri.parse("package:" + getPackageName()));
                            startActivity(intent);
                        } catch (ActivityNotFoundException e) {
                            startActivity(new Intent(
                                    Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                        }
                    })
                    .setNegativeButton(android.R.string.cancel,
                            (dialog, which) -> mPendingAndroidShortcut = -1)
                    .show();
            return;
        }
        String name = getString(type == StorageStore.TYPE_ANDROID_DATA
                ? R.string.file_browser_add_android_data
                : R.string.file_browser_add_android_obb);
        StorageStore.Entry shortcut = StorageStore.addAndroidShortcut(this, type, name);
        showStorageList();
        toastSafe(getString(R.string.file_browser_added, shortcut.name), Toast.LENGTH_SHORT);
    }

    /** FTP / SFTP / SMB 连接配置表单：existing 为 null 时添加，否则编辑已有连接 */
    private void showNetworkStorageForm(int type, StorageStore.Entry existing) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(8), dp(20), 0);

        EditText hostInput = addField(root, R.string.file_browser_host_hint, false,
                existing == null ? null : existing.host);
        EditText portInput = addField(root, R.string.file_browser_port_hint, false,
                existing != null ? String.valueOf(existing.port)
                        : (type == StorageStore.TYPE_FTP ? "21"
                        : (type == StorageStore.TYPE_SFTP ? "22" : "445")));
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText domainInput = type == StorageStore.TYPE_SMB
                ? addField(root, R.string.file_browser_domain_hint, false,
                        existing == null ? null : existing.domain) : null;
        final CheckBox anonymousBox = type == StorageStore.TYPE_FTP ? new CheckBox(this) : null;
        if (anonymousBox != null) {
            anonymousBox.setText(R.string.file_browser_anonymous);
            anonymousBox.setChecked(existing != null && existing.anonymous);
            root.addView(anonymousBox);
        }
        EditText userInput = addField(root, R.string.file_browser_user_hint, false,
                existing == null ? null : existing.username);
        EditText passwordInput = addField(root, R.string.file_browser_password_hint, true,
                existing == null ? null : existing.password);
        EditText pathInput = addField(root, R.string.file_browser_path_hint, false,
                existing == null ? null : existing.path);

        int titleRes;
        if (existing != null) {
            titleRes = R.string.file_browser_edit_storage;
        } else {
            switch (type) {
                case StorageStore.TYPE_FTP:
                    titleRes = R.string.file_browser_add_ftp;
                    break;
                case StorageStore.TYPE_SFTP:
                    titleRes = R.string.file_browser_add_sftp;
                    break;
                default:
                    titleRes = R.string.file_browser_add_smb;
                    break;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(titleRes)
                .setView(root)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String host = hostInput.getText().toString().trim();
                    int scheme = host.indexOf("://");
                    if (scheme >= 0) host = host.substring(scheme + 3);
                    int slash = host.indexOf('/');
                    if (slash >= 0) host = host.substring(0, slash);
                    if (TextUtils.isEmpty(host)) {
                        toastSafe(R.string.file_browser_need_host, Toast.LENGTH_SHORT);
                        return;
                    }
                    int port = 0;
                    if (portInput != null) {
                        try {
                            port = Integer.parseInt(portInput.getText().toString().trim());
                            if (port <= 0 || port > 65535) port = 0;
                        } catch (NumberFormatException ignored) {
                            port = 0;
                        }
                    }
                    if (port <= 0) {
                        port = type == StorageStore.TYPE_FTP ? 21
                                : (type == StorageStore.TYPE_SFTP ? 22 : 445);
                    }
                    boolean anonymous = anonymousBox != null && anonymousBox.isChecked();
                    String user = anonymous ? "" : userInput.getText().toString().trim();
                    String pass = anonymous ? "" : passwordInput.getText().toString();
                    String domain = domainInput != null
                            ? domainInput.getText().toString().trim() : "";
                    String path = pathInput != null
                            ? pathInput.getText().toString().trim() : "";
                    StorageStore.Entry entry;
                    try {
                        if (existing != null) {
                            entry = StorageStore.updateNetwork(this, existing,
                                    host, port, user, pass, domain, path, anonymous);
                        } else {
                            entry = StorageStore.addNetwork(this, type, "",
                                    host, port, user, pass, domain, path, anonymous);
                        }
                    } catch (Throwable t) {
                        android.util.Log.w("FileBrowserActivity",
                                "Failed to save network storage", t);
                        entry = null;
                    }
                    if (entry == null) {
                        toastSafe(existing != null
                                ? R.string.file_browser_edit_failed
                                : R.string.file_browser_add_failed, Toast.LENGTH_SHORT);
                        return;
                    }
                    showStorageList();
                    toastSafe(getString(existing != null
                            ? R.string.file_browser_updated
                            : R.string.file_browser_added, entry.name), Toast.LENGTH_SHORT);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** 长按存储条目：网络存储可编辑连接信息，SAF / 本地目录可重命名，均可移除 */
    private void showStorageItemMenu(final StorageStore.Entry entry) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (entry.type == StorageStore.TYPE_FTP || entry.type == StorageStore.TYPE_SFTP
                || entry.type == StorageStore.TYPE_SMB) {
            labels.add(getString(R.string.file_browser_edit_storage));
            actions.add(() -> showNetworkStorageForm(entry.type, entry));
        }
        labels.add(getString(R.string.file_browser_rename_storage));
        actions.add(() -> showRenameStorage(entry));
        labels.add(getString(R.string.file_browser_remove_storage));
        actions.add(() -> {
            closeFsAsync(entry.id);
            StorageStore.remove(this, entry);
            clearLastPosition();
            showStorageList();
            toastSafe(getString(R.string.file_browser_removed, entry.name), Toast.LENGTH_SHORT);
        });
        new AlertDialog.Builder(this)
                .setTitle(entry.name)
                .setItems(labels.toArray(new String[0]), (dialog, which) ->
                        actions.get(which).run())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** 重命名存储空间（SAF / Android/data / Android/obb / 网络存储均可） */
    private void showRenameStorage(final StorageStore.Entry entry) {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        TextInputLayout field = new TextInputLayout(this);
        field.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        field.setHint(getString(R.string.file_browser_rename_hint));
        field.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 文本要等输入框挂进 TextInputLayout 之后再填：
        // 先填的话布局收不到文字变化，浮动标签会压在文字上
        input.setText(entry.name);
        input.setSelection(input.getText().length());
        new AlertDialog.Builder(this)
                .setTitle(R.string.file_browser_rename_storage)
                .setView(dialogBody(field))
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String name = input.getText().toString().trim();
                    if (TextUtils.isEmpty(name) || name.equals(entry.name)) return;
                    StorageStore.Entry updated = StorageStore.rename(this, entry, name);
                    if (updated == null) {
                        toastSafe(R.string.file_browser_edit_failed, Toast.LENGTH_SHORT);
                        return;
                    }
                    showStorageList();
                    toastSafe(getString(R.string.file_browser_updated, updated.name),
                            Toast.LENGTH_SHORT);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** 表单输入框：Material 浮动标签 + 单行 */
    private EditText addField(LinearLayout root, int hintRes, boolean password, String defaultValue) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        if (password) {
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        } else {
            input.setInputType(InputType.TYPE_CLASS_TEXT);
        }
        TextInputLayout field = new TextInputLayout(this);
        field.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        field.setHint(getString(hintRes));
        field.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        root.addView(field, lp);
        // 挂进布局后再填初值，否则浮动标签会压在文字上
        if (defaultValue != null) input.setText(defaultValue);
        return input;
    }

    /** 弹窗内容外层：留出对话框内边距，内容不再贴着边框 */
    private View dialogBody(View content) {
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return box;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    private void onTreePicked(Uri treeUri) {
        if (treeUri == null) return;
        if (isUiDead()) return;
        StorageStore.Entry entry = null;
        try {
            entry = StorageStore.addDocumentTree(this, treeUri);
        } catch (Throwable t) {
            // 选择器返回的 URI 可能没有持久化授权，这里兜住不崩
            android.util.Log.w("FileBrowserActivity", "Failed to add document tree", t);
        }
        if (entry == null) {
            toastSafe(R.string.file_browser_add_failed, Toast.LENGTH_SHORT);
            return;
        }
        showStorageList();
        toastSafe(getString(R.string.file_browser_added, entry.name), Toast.LENGTH_SHORT);
    }

    private StorageStore.Entry findStorage(long id) {
        for (StorageStore.Entry entry : StorageStore.load(this)) {
            if (entry.id == id) return entry;
        }
        return null;
    }

    /** 回到「存储空间」列表 */
    private void showStorageList() {
        mLoadGeneration++;
        closeAllFs();
        mAtRoot = true;
        mCurrentStorage = null;
        mCrumbs.clear();
        mItems.clear();
        mItems.addAll(StorageStore.load(this));
        mPathText.setText(R.string.file_browser_storages);
        mFab.setVisibility(View.VISIBLE);
        mAdapter.notifyDataSetChanged();
        updateEmptyView(true);
    }

    /** 记住上次浏览到的位置：退出面板后再次打开直接回到该目录 */
    private void saveLastPosition() {
        if (mCurrentStorage == null || mCrumbs.isEmpty()) return;
        try {
            JSONArray paths = new JSONArray();
            JSONArray names = new JSONArray();
            for (Crumb crumb : mCrumbs) {
                paths.put(crumb.path);
                names.put(crumb.name);
            }
            getSharedPreferences(PREF_LAST, MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_LAST_STORAGE, mCurrentStorage.id)
                    .putString(KEY_LAST_PATHS, paths.toString())
                    .putString(KEY_LAST_NAMES, names.toString())
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    /** 恢复上次的位置；存储已被移除或数据损坏时返回 false，落到存储列表 */
    private boolean restoreLastPosition() {
        SharedPreferences prefs = getSharedPreferences(PREF_LAST, MODE_PRIVATE);
        long id = prefs.getLong(KEY_LAST_STORAGE, -1L);
        String paths = prefs.getString(KEY_LAST_PATHS, null);
        String names = prefs.getString(KEY_LAST_NAMES, null);
        if (id < 0 || paths == null || names == null) return false;
        StorageStore.Entry entry = findStorage(id);
        if (entry == null) {
            clearLastPosition();
            return false;
        }
        try {
            JSONArray ps = new JSONArray(paths);
            JSONArray ns = new JSONArray(names);
            if (ps.length() == 0 || ps.length() != ns.length()) return false;
            mAtRoot = false;
            mCurrentStorage = entry;
            for (int i = 0; i < ps.length(); i++) {
                mCrumbs.add(new Crumb(ps.getString(i), ns.getString(i)));
            }
            mFab.setVisibility(View.GONE);
            loadChildren();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 清掉记住的位置（对应存储被移除时） */
    private void clearLastPosition() {
        getSharedPreferences(PREF_LAST, MODE_PRIVATE).edit().clear().apply();
    }

    /** 进入某个存储空间的根目录 */
    private void openStorage(StorageStore.Entry entry) {
        String rootPath = entry.isDocumentStorage()
                ? entry.documentId()
                : RemoteFs.rootPath(entry);
        mAtRoot = false;
        mCurrentStorage = entry;
        mCrumbs.clear();
        mCrumbs.add(new Crumb(rootPath, entry.name));
        mFab.setVisibility(View.GONE);
        loadChildren();
    }

    private String currentPath() {
        return mCrumbs.isEmpty() ? "/" : mCrumbs.get(mCrumbs.size() - 1).path;
    }

    /** 加载当前目录的子项：目录在前、文件在后，各自按名称排序 */
    private void loadChildren() {
        mLoadGeneration++;
        mItems.clear();
        if (mCurrentStorage == null) return;
        saveLastPosition();
        if (mCurrentStorage.isDocumentStorage()) {
            loadDocumentChildren();
        } else {
            loadRemoteChildren(mLoadGeneration, mCurrentStorage, currentPath());
        }
    }

    /** SAF 目录树 */
    private void loadDocumentChildren() {
        Uri treeUri = mCurrentStorage.treeUri();
        String docId = currentPath();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        boolean failed = false;
        try (Cursor cursor = getContentResolver().query(childrenUri, CHILD_PROJECTION,
                null, null, null)) {
            if (cursor == null) throw new IllegalStateException("Unable to query children");
            while (cursor.moveToNext()) {
                String id = stringAt(cursor, DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                String name = stringAt(cursor, DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                String mime = stringAt(cursor, DocumentsContract.Document.COLUMN_MIME_TYPE);
                if (TextUtils.isEmpty(id)) continue;
                if (TextUtils.isEmpty(name)) name = id;
                boolean dir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)
                        || (mime == null && !name.contains("."));
                long size = longAt(cursor, DocumentsContract.Document.COLUMN_SIZE);
                long modified = longAt(cursor, DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                Uri uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                mItems.add(new FileItem(id, name, mime, dir, size, modified, uri));
            }
        } catch (Throwable e) {
            failed = true;
        }
        List<FileItem> sorted = new ArrayList<>();
        for (Object item : mItems) sorted.add((FileItem) item);
        Collections.sort(sorted, ITEM_COMPARATOR);
        mItems.clear();
        mItems.addAll(sorted);
        updatePathText();
        mAdapter.notifyDataSetChanged();
        updateEmptyView(false);
        if (failed) {
            toastSafe(R.string.file_browser_read_failed, Toast.LENGTH_LONG);
        }
    }

    /** 服务器空间与本地快捷目录：在后台线程列目录，避免阻塞 UI，捕获 Throwable 防止协议库错误导致闪退 */
    private void loadRemoteChildren(final int generation, final StorageStore.Entry storage,
                                    final String path) {
        mEmptyView.setVisibility(View.VISIBLE);
        mEmptyText.setText(R.string.file_browser_loading);
        mAddEmptyButton.setVisibility(View.GONE);
        mExecutor.execute(() -> {
            List<FileItem> items = new ArrayList<>();
            String error = null;
            try {
                listRemoteChildren(storage, path, items);
            } catch (Throwable first) {
                // 缓存中的连接可能已失效（服务器重启/网络切换）：关掉重建一次
                android.util.Log.w("FileBrowserActivity",
                        "List failed, retry with a fresh connection: " + storage.name, first);
                closeFs(storage.id);
                try {
                    listRemoteChildren(storage, path, items);
                } catch (Throwable second) {
                    error = errorText(second);
                    android.util.Log.w("FileBrowserActivity",
                            "Failed to list " + storage.name, second);
                }
            }
            final String finalError = error;
            runOnUiThread(() -> {
                if (generation != mLoadGeneration || isUiDead()) return;
                mItems.clear();
                mItems.addAll(items);
                updatePathText();
                mAdapter.notifyDataSetChanged();
                updateEmptyView(false);
                if (finalError != null) {
                    toastSafe(getString(storage.isAndroidShortcut()
                            ? R.string.file_browser_read_failed
                            : R.string.file_browser_network_failed, finalError),
                            Toast.LENGTH_LONG);
                }
            });
        });
    }

    /** 用缓存连接列出目录内容（供首次尝试与重试共用） */
    private void listRemoteChildren(StorageStore.Entry storage, String path,
                                    List<FileItem> out) throws Throwable {
        RemoteFs fs = obtainFs(storage);
        for (RemoteFs.RemoteItem remote : fs.list(path)) {
            out.add(new FileItem(remote.path, remote.name, null, remote.directory,
                    remote.size, remote.modified, null));
        }
        Collections.sort(out, ITEM_COMPARATOR);
    }

    /** 取缓存连接，没有则新建并放入缓存 */
    private RemoteFs obtainFs(StorageStore.Entry storage) throws Throwable {
        if (mDestroyed) {
            throw new java.io.IOException("page destroyed");
        }
        synchronized (mFsCache) {
            RemoteFs cached = mFsCache.get(storage.id);
            if (cached != null) return cached;
            RemoteFs fs = RemoteFs.create(storage);
            mFsCache.put(storage.id, fs);
            return fs;
        }
    }

    /** 关闭并移除指定存储的缓存连接（连接彻底断掉后才返回，失败重试路径在后台线程调用） */
    private void closeFs(long storageId) {
        synchronized (mFsCache) {
            RemoteFs fs = mFsCache.remove(storageId);
            if (fs != null) closeQuietly(fs);
        }
    }

    /** 主线程用的关闭：断连要走网络，放后台线程，避免返回时界面卡住 */
    private void closeFsAsync(long storageId) {
        RemoteFs fs;
        synchronized (mFsCache) {
            fs = mFsCache.remove(storageId);
        }
        if (fs != null) {
            closeInBackground(Collections.singletonList(fs));
        }
    }

    /** 关闭全部缓存连接（回到存储列表 / 页面销毁时调用） */
    private void closeAllFs() {
        Map<Long, RemoteFs> closing;
        synchronized (mFsCache) {
            closing = new HashMap<>(mFsCache);
            mFsCache.clear();
        }
        closeInBackground(closing.values());
    }

    /** 后台关闭连接：断连有网络往返，放主线程遇到断网会直接卡死 */
    private static void closeInBackground(Collection<RemoteFs> list) {
        Thread closer = new Thread(() -> {
            for (RemoteFs fs : list) {
                closeQuietly(fs);
            }
        }, "file-browser-fs-close");
        closer.setDaemon(true);
        closer.start();
    }

    private static void closeQuietly(RemoteFs fs) {
        try {
            fs.close();
        } catch (Throwable ignored) {
        }
    }

    private static String errorText(Throwable t) {
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }

    private void updatePathText() {
        StringBuilder path = new StringBuilder();
        for (Crumb crumb : mCrumbs) {
            if (path.length() > 0) path.append("  ›  ");
            path.append(crumb.name);
        }
        mPathText.setText(path.toString());
    }

    private void updateEmptyView(boolean storageList) {
        if (!mItems.isEmpty()) {
            mEmptyView.setVisibility(View.GONE);
            return;
        }
        mEmptyView.setVisibility(View.VISIBLE);
        mEmptyText.setText(storageList
                ? R.string.file_browser_empty_storages : R.string.file_browser_empty_dir);
        mAddEmptyButton.setVisibility(storageList ? View.VISIBLE : View.GONE);
    }

    private void onItemClick(int position) {
        Object item = mItems.get(position);
        if (item instanceof StorageStore.Entry) {
            openStorage((StorageStore.Entry) item);
            return;
        }
        FileItem file = (FileItem) item;
        if (file.directory) {
            mCrumbs.add(new Crumb(file.path, file.name));
            loadChildren();
            return;
        }
        Uri uri = file.uri;
        if (uri == null && mCurrentStorage != null && mCurrentStorage.isAndroidShortcut()) {
            try {
                uri = FileProvider.getUriForFile(this, FILE_PROVIDER_AUTHORITY, new File(file.path));
            } catch (Exception ignored) {
            }
        }
        if (uri != null) {
            String mime = !TextUtils.isEmpty(file.mime) ? file.mime : guessMime(file.name);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, mime);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivity(Intent.createChooser(intent, file.name));
            } catch (ActivityNotFoundException e) {
                toastSafe(R.string.file_browser_open_failed, Toast.LENGTH_SHORT);
            }
        } else {
            openRemoteFile(mCurrentStorage, file);
        }
    }

    /** 远程文件先下载到 app 私有目录，再经 FileProvider 交给系统应用打开；复用浏览时的缓存连接 */
    private void openRemoteFile(final StorageStore.Entry storage, final FileItem file) {
        if (mDownloadRunning) {
            toastSafe(R.string.file_browser_downloading, Toast.LENGTH_SHORT);
            return;
        }
        mDownloadRunning = true;
        mDownloadCancelled = false;
        showDownloadDialog(file);
        mDownloadExecutor.execute(() -> {
            File target = null;
            String error = null;
            boolean canceled = false;
            try {
                File dir = new File(getExternalFilesDir(null), "browser_tmp");
                if (!dir.exists() && !dir.mkdirs()) {
                    throw new IllegalStateException("Cannot create temp directory");
                }
                String safeName = file.name.replace("/", "_").replace("\\", "_");
                target = new File(dir, safeName);
                try {
                    download(storage, file, target);
                } catch (Throwable first) {
                    if (mDownloadCancelled) {
                        throw first;
                    }
                    // 缓存连接失效：关掉重连一次
                    closeFs(storage.id);
                    download(storage, file, target);
                }
            } catch (Throwable t) {
                if (mDownloadCancelled) {
                    canceled = true;
                } else {
                    error = errorText(t);
                    android.util.Log.w("FileBrowserActivity", "Failed to open " + file.name, t);
                }
            }
            final File finalTarget = target;
            final String finalError = error;
            final boolean finalCanceled = canceled;
            runOnUiThread(() -> {
                mDownloadRunning = false;
                if (isUiDead()) return;
                dismissDownloadDialog();
                if (finalCanceled) {
                    // 取消：删掉半成品，避免下次打开时拿到残缺文件
                    if (finalTarget != null) {
                        //noinspection ResultOfMethodCallIgnored
                        finalTarget.delete();
                    }
                    return;
                }
                if (finalError != null || finalTarget == null) {
                    toastSafe(getString(R.string.file_browser_download_failed,
                            finalError != null ? finalError : "Unknown error"),
                            Toast.LENGTH_LONG);
                    return;
                }
                Uri uri;
                try {
                    uri = FileProvider.getUriForFile(this, FILE_PROVIDER_AUTHORITY, finalTarget);
                } catch (Exception e) {
                    toastSafe(R.string.file_browser_open_failed, Toast.LENGTH_SHORT);
                    return;
                }
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(uri, guessMime(file.name));
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivity(Intent.createChooser(intent, file.name));
                } catch (ActivityNotFoundException | IllegalArgumentException e) {
                    toastSafe(R.string.file_browser_open_failed, Toast.LENGTH_SHORT);
                }
            });
        });
    }

    /** 用缓存连接下载远程文件到目标位置，同时回报进度 */
    private void download(StorageStore.Entry storage, FileItem file, File target) throws Throwable {
        try (InputStream in = obtainFs(storage).open(file.path);
             FileOutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[8192];
            int n;
            long done = 0;
            long lastReport = 0;
            mDownloadStartMs = SystemClock.uptimeMillis();
            mDownloadLastBytes = 0;
            mDownloadLastMs = mDownloadStartMs;
            while ((n = in.read(buf)) >= 0) {
                if (mDownloadCancelled) {
                    throw new IOException("canceled");
                }
                out.write(buf, 0, n);
                done += n;
                long now = SystemClock.uptimeMillis();
                // 最多每 120ms 回报一次，避免频繁刷新对话框
                if (now - lastReport >= 120) {
                    lastReport = now;
                    reportDownloadProgress(done, file.size);
                }
            }
            reportDownloadProgress(done, file.size);
        }
    }

    /** 汇报下载进度（后台线程调用） */
    private void reportDownloadProgress(final long done, final long total) {
        final long now = SystemClock.uptimeMillis();
        final long bytes = done - mDownloadLastBytes;
        final long elapsed = now - mDownloadLastMs;
        if (elapsed > 0) {
            mDownloadSpeed = bytes * 1000L / elapsed;
            mDownloadLastBytes = done;
            mDownloadLastMs = now;
        }
        final long speed = mDownloadSpeed;
        runOnUiThread(() -> {
            if (mDownloadDialog == null || isUiDead()) {
                return;
            }
            if (mDownloadProgress == null || mDownloadStatus == null) {
                return;
            }
            if (total > 0) {
                int pct = (int) Math.min(100L, done * 100L / total);
                mDownloadProgress.setIndeterminate(false);
                mDownloadProgress.setProgress(pct);
                mDownloadStatus.setText(speed > 0
                        ? getString(R.string.file_browser_download_progress_speed, pct,
                        formatSize(done), formatSize(total), formatSize(speed) + "/s")
                        : getString(R.string.file_browser_download_progress, pct,
                        formatSize(done), formatSize(total)));
            } else {
                // 服务器没给大小：只能显示已下载字节数
                mDownloadProgress.setIndeterminate(true);
                mDownloadStatus.setText(getString(R.string.file_browser_download_unknown_size,
                        formatSize(done), speed > 0 ? formatSize(speed) + "/s" : "…"));
            }
        });
    }

    /** 显示下载进度对话框 */
    private void showDownloadDialog(FileItem file) {
        dismissDownloadDialog();
        View view = getLayoutInflater().inflate(R.layout.dialog_download, null, false);
        mDownloadTitle = view.findViewById(R.id.dl_title);
        mDownloadProgress = view.findViewById(R.id.dl_progress);
        mDownloadStatus = view.findViewById(R.id.dl_status);
        mDownloadTitle.setText(file.name);
        if (file.size > 0) {
            mDownloadProgress.setIndeterminate(false);
            mDownloadProgress.setProgress(0);
            mDownloadStatus.setText(getString(R.string.file_browser_download_progress, 0,
                    formatSize(0), formatSize(file.size)));
        } else {
            mDownloadProgress.setIndeterminate(true);
            mDownloadStatus.setText(getString(R.string.file_browser_download_unknown_size,
                    formatSize(0), "…"));
        }
        mDownloadDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.file_browser_download_progress_title)
                .setView(view)
                .setNegativeButton(android.R.string.cancel, (d, w) -> mDownloadCancelled = true)
                .setCancelable(true)
                .create();
        mDownloadDialog.setOnCancelListener(d -> mDownloadCancelled = true);
        mDownloadDialog.setOnDismissListener(d -> {
            mDownloadDialog = null;
            mDownloadProgress = null;
            mDownloadStatus = null;
            mDownloadTitle = null;
        });
        mDownloadDialog.show();
    }

    /** 关闭下载进度对话框 */
    private void dismissDownloadDialog() {
        if (mDownloadDialog != null) {
            mDownloadDialog.dismiss();
            mDownloadDialog = null;
        }
        mDownloadProgress = null;
        mDownloadStatus = null;
        mDownloadTitle = null;
    }

    /** 存储入口左滑移除（仅根目录的存储列表可滑，文件列表不可滑） */
    private void setupSwipeToRemove() {
        /** 「移除存储空间」按钮的固定宽度（dp） */
        final float swipeButtonDp = 120f;
        ItemTouchHelper.SimpleCallback callback =
                new ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT) {
                    @Override
                    public boolean onMove(RecyclerView recyclerView,
                                          RecyclerView.ViewHolder viewHolder,
                                          RecyclerView.ViewHolder target) {
                        return false;
                    }

                    @Override
                    public int getSwipeDirs(RecyclerView recyclerView,
                                            RecyclerView.ViewHolder viewHolder) {
                        int pos = viewHolder.getAdapterPosition();
                        if (!mAtRoot || pos < 0 || pos >= mItems.size()
                                || !(mItems.get(pos) instanceof StorageStore.Entry)) {
                            return 0;
                        }
                        return ItemTouchHelper.LEFT;
                    }

                    @Override
                    public float getSwipeThreshold(RecyclerView.ViewHolder viewHolder) {
                        // 滑出按钮全宽才触发移除；配合 onChildDraw 的 clamp，
                        // 保证红色按钮完全露出后松手才会移除
                        float density = getResources().getDisplayMetrics().density;
                        int width = viewHolder.itemView.getWidth();
                        return width > 0
                                ? Math.min(0.5f, swipeButtonDp * density / width) : 0.5f;
                    }

                    @Override
                    public float getSwipeEscapeVelocity(float defaultValue) {
                        // 禁用速度触发：快速轻扫不再移除，仅按滑动距离判断
                        return Float.MAX_VALUE;
                    }

                    @Override
                    public void onSwiped(RecyclerView.ViewHolder viewHolder, int direction) {
                        int pos = viewHolder.getAdapterPosition();
                        if (pos < 0 || pos >= mItems.size()) return;
                        StorageStore.Entry entry = (StorageStore.Entry) mItems.get(pos);
                        closeFsAsync(entry.id);
                        StorageStore.remove(FileBrowserActivity.this, entry);
                        clearLastPosition();
                        showStorageList();
                        toastSafe(getString(R.string.file_browser_removed, entry.name),
                                Toast.LENGTH_SHORT);
                    }

                    @Override
                    public void onChildDraw(Canvas c, RecyclerView recyclerView,
                                            RecyclerView.ViewHolder viewHolder,
                                            float dX, float dY, int actionState,
                                            boolean isCurrentlyActive) {
                        if (actionState == ItemTouchHelper.ACTION_STATE_SWIPE && dX < 0) {
                            View itemView = viewHolder.itemView;
                            float density = getResources().getDisplayMetrics().density;
                            float buttonW = swipeButtonDp * density;
                            // 红块跟着条目一起滑，紧贴条目右缘（与列表接续）
                            float itemRight = itemView.getRight() + dX;
                            float listRight = itemView.getRight();
                            float left = itemRight;
                            float right = itemRight + buttonW;
                            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                            paint.setColor(Color.parseColor("#D9534F"));
                            c.drawRect(left, itemView.getTop(), right, itemView.getBottom(), paint);
                            String text = getString(R.string.file_browser_remove_storage);
                            paint.setColor(Color.WHITE);
                            paint.setTextSize(14 * density);
                            // 文字跟着红块左缘滑入，屏幕放不下时先贴住右边缘
                            float textW = paint.measureText(text);
                            float textX = Math.min(left + 12 * density,
                                    listRight - textW - 8 * density);
                            paint.setTextAlign(Paint.Align.LEFT);
                            c.drawText(text, textX,
                                    (itemView.getTop() + itemView.getBottom()) / 2f
                                            + 5 * density, paint);
                            // 条目最多滑出按钮宽度 + 2dp，完全露出按钮后才会达到移除阈值
                            dX = Math.max(dX, -(buttonW + 2 * density));
                        }
                        super.onChildDraw(c, recyclerView, viewHolder, dX, dY,
                                actionState, isCurrentlyActive);
                    }
                };
        new ItemTouchHelper(callback).attachToRecyclerView(mRecyclerView);
    }

    private static String guessMime(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "*/*";
        String ext = name.substring(dot + 1).toLowerCase(Locale.US);
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return mime != null ? mime : "*/*";
    }

    private static String stringAt(Cursor cursor, String column) {
        int index = cursor.getColumnIndex(column);
        return index < 0 || cursor.isNull(index) ? null : cursor.getString(index);
    }

    private static long longAt(Cursor cursor, String column) {
        int index = cursor.getColumnIndex(column);
        return index < 0 || cursor.isNull(index) ? 0L : cursor.getLong(index);
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024d);
        if (bytes < 1024L * 1024 * 1024)
            return String.format(Locale.US, "%.1f MB", bytes / (1024d * 1024));
        return String.format(Locale.US, "%.2f GB", bytes / (1024d * 1024 * 1024));
    }

    private String formatTime(long millis) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date(millis));
    }

    private final class BrowserAdapter extends RecyclerView.Adapter<BrowserAdapter.ViewHolder> {

        @Override
        public ViewHolder onCreateViewHolder(android.view.ViewGroup parent, int viewType) {
            View view = getLayoutInflater().inflate(R.layout.item_file_browser, parent, false);
            return new ViewHolder(view);
        }

        @Override
        public void onBindViewHolder(ViewHolder holder, int position) {
            Object item = mItems.get(position);
            if (item instanceof StorageStore.Entry) {
                StorageStore.Entry entry = (StorageStore.Entry) item;
                holder.icon.setImageResource(R.drawable.ic_browser_storage);
                holder.name.setText(entry.name);
                holder.detail.setText(entry.subtitle());
            } else {
                FileItem file = (FileItem) item;
                holder.icon.setImageResource(file.directory
                        ? R.drawable.ic_browser_folder : R.drawable.ic_browser_file);
                holder.name.setText(file.name);
                if (file.directory) {
                    holder.detail.setText(R.string.file_browser_size_dir);
                } else {
                    String detail = formatSize(file.size);
                    if (file.modified > 0) detail += "  ·  " + formatTime(file.modified);
                    holder.detail.setText(detail);
                }
            }
        }

        @Override
        public int getItemCount() {
            return mItems.size();
        }

        final class ViewHolder extends RecyclerView.ViewHolder {
            final android.widget.ImageView icon;
            final TextView name;
            final TextView detail;

            ViewHolder(View view) {
                super(view);
                icon = view.findViewById(R.id.icon);
                name = view.findViewById(R.id.name);
                detail = view.findViewById(R.id.detail);
                view.setOnClickListener(v -> {
                    int pos = getAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) onItemClick(pos);
                });
                view.setOnLongClickListener(v -> {
                    int pos = getAdapterPosition();
                    if (pos == RecyclerView.NO_POSITION) return false;
                    Object item = mItems.get(pos);
                    if (!(item instanceof StorageStore.Entry)) return false;
                    showStorageItemMenu((StorageStore.Entry) item);
                    return true;
                });
            }
        }
    }
}
