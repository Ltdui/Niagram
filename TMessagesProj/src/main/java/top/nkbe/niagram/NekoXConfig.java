package top.nkbe.niagram;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.text.InputType;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.PushListenerController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.LaunchActivity;

import java.util.Locale;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import java.util.concurrent.atomic.AtomicInteger;

import kotlin.Unit;
import top.nkbe.niagram.helpers.AppRestartHelper;
import top.nkbe.niagram.ui.BottomBuilder;
import top.nkbe.niagram.utils.AndroidUtil;

public class NekoXConfig {

    public static final int TITLE_TYPE_TEXT = 0;
    public static final int TITLE_TYPE_ICON = 1;
    public static final int TITLE_TYPE_MIX = 2;

    public static final int API_TYPE_DEFAULT = 0;
    public static final int API_TYPE_OFFICIAL = 1;
    public static final int API_TYPE_CUSTOM = 2;

    public static final int OFFICIAL_APP_ID = 6;
    public static final String OFFICIAL_APP_HASH = "eb06d4abfb49dc3eeb1aeb98ae0f581e";

    public static SharedPreferences preferences = ApplicationLoader.applicationContext.getSharedPreferences("nekox_config", Context.MODE_PRIVATE);

    public static int customApi = preferences.getInt("custom_api", 0);
    public static int customAppId = preferences.getInt("custom_app_id", 0);
    public static String customAppHash = loadCustomHash();

    private static final String API_KEY_ALIAS = "niagram.telegram.api.hash";
    private static final int GCM_IV_BYTES = 12;
    private static final int HASH_PAYLOAD_BYTES = GCM_IV_BYTES + 32 + 16;

    private static AtomicFile hashFile() {
        return new AtomicFile(new File(ApplicationLoader.applicationContext.getNoBackupFilesDir(),
                "telegram_custom_api_hash.v1"));
    }

    private static SecretKey hashKey(boolean create) throws Exception {
        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        if (keys.containsAlias(API_KEY_ALIAS)) return (SecretKey) keys.getKey(API_KEY_ALIAS, null);
        if (!create) throw new IllegalStateException("Telegram API key not available");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(API_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    private static String loadCustomHash() {
        if (customApi != API_TYPE_CUSTOM && customApi != 3) return "";
        try {
            AtomicFile file = hashFile();
            if (file.getBaseFile().isFile()) {
                byte[] payload = file.readFully();
                if (payload.length != HASH_PAYLOAD_BYTES) return "";
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, hashKey(false),
                        new GCMParameterSpec(128, Arrays.copyOf(payload, GCM_IV_BYTES)));
                return new String(cipher.doFinal(payload, GCM_IV_BYTES, payload.length - GCM_IV_BYTES),
                        StandardCharsets.US_ASCII);
            }
            String previous = preferences.getString("custom_app_hash", "");
            if (previous.matches("[0-9a-fA-F]{32}") && storeCustomHash(previous)) {
                preferences.edit().remove("custom_app_hash").commit();
                return previous;
            }
        } catch (Exception ignored) {
            // A lost or invalidated Keystore key requires local re-entry.
        }
        return "";
    }

    private static boolean storeCustomHash(String hash) {
        if (!hash.matches("[0-9a-fA-F]{32}")) return false;
        AtomicFile file = hashFile();
        FileOutputStream output = null;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, hashKey(true));
            byte[] nonce = cipher.getIV();
            if (nonce.length != GCM_IV_BYTES) return false;
            byte[] ciphertext = cipher.doFinal(hash.getBytes(StandardCharsets.US_ASCII));
            output = file.startWrite();
            output.write(nonce);
            output.write(ciphertext);
            file.finishWrite(output);
            return true;
        } catch (Exception ignored) {
            if (output != null) file.failWrite(output);
            return false;
        }
    }

    public static boolean hasConfiguredTelegramApi() {
        return currentAppId() > 0 && currentAppHash().matches("[0-9a-fA-F]{32}");
    }

    public static int currentAppId() {
        if (customApi == API_TYPE_OFFICIAL) {
            return OFFICIAL_APP_ID;
        } else if (customApi == API_TYPE_CUSTOM || customApi == 3) {
            return customAppId;
        } else {
            return BuildConfig.APP_ID;
        }
    }

    public static String currentAppHash() {
        if (customApi == API_TYPE_OFFICIAL) {
            return OFFICIAL_APP_HASH;
        } else if (customApi == API_TYPE_CUSTOM || customApi == 3) {
            return customAppHash;
        } else {
            return BuildConfig.APP_HASH;
        }
    }

    public static void saveCustomApi() {
        if (customApi != API_TYPE_CUSTOM && customApi != 3) hashFile().delete();
        preferences.edit()
                .putInt("custom_api", customApi)
                .putInt("custom_app_id", customAppId)
                .remove("custom_app_hash")
                .commit();
    }

    public static String formatLang(String name) {
        if (name == null || name.isEmpty()) {
            return getString(R.string.Default);
        } else {
            Locale locale = Locale.forLanguageTag(name.replace('_', '-'));
            return locale.getDisplayName(LocaleController.getInstance().currentLocale);
        }
    }

    public static int getNotificationColor() {
        int color = 0;
        Configuration configuration = ApplicationLoader.applicationContext.getResources().getConfiguration();
        boolean isDark = (configuration.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        if (isDark) {
            color = 0xffffffff;
        } else {
            if (Theme.getActiveTheme().hasAccentColors()) {
                color = Theme.getActiveTheme().getAccentColor(Theme.getActiveTheme().currentAccentId);
            }
            if (Theme.getActiveTheme().isDark() || color == 0) {
                color = Theme.getColor(Theme.key_actionBarDefault);
            }
            // too bright
            if (AndroidUtilities.computePerceivedBrightness(color) >= 0.721f) {
                color = Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader) | 0xff000000;
            }
        }
        return color;
    }

    public static void showCustomApiBottomSheet(BaseFragment fragment) {
        final Context context = fragment.getContext();
        if (context == null) return;

        AtomicInteger useApiType = new AtomicInteger(customApi == 3 ? API_TYPE_CUSTOM : customApi);
        BottomBuilder builder = new BottomBuilder(context);
        EditText[] inputs = new EditText[2];

        builder.addTitle(getString(R.string.CustomApi), true, getString(R.string.UseCustomApiNotice));

        builder.addRadioItem(getString(R.string.CustomApiDefault), useApiType.get() == API_TYPE_DEFAULT, (cell) -> {
            useApiType.set(API_TYPE_DEFAULT);
            builder.doRadioCheck(cell);
            for (EditText input : inputs) {
                input.setVisibility(View.GONE);
            }
            return Unit.INSTANCE;
        });

        /* The developer-owned API setup does not borrow another client identity. */
        if (BuildConfig.APP_ID != 0) builder.addRadioItem(getString(R.string.CustomApiOfficial), useApiType.get() == API_TYPE_OFFICIAL, (cell) -> {
            useApiType.set(API_TYPE_OFFICIAL);
            builder.doRadioCheck(cell);
            for (EditText input : inputs) {
                input.setVisibility(View.GONE);
            }
            return Unit.INSTANCE;
        });

        builder.addRadioItem(getString(R.string.CustomApiCustom), useApiType.get() == API_TYPE_CUSTOM, (cell) -> {
            useApiType.set(API_TYPE_CUSTOM);
            builder.doRadioCheck(cell);
            for (EditText input : inputs) {
                input.setVisibility(View.VISIBLE);
            }
            return Unit.INSTANCE;
        });

        inputs[0] = builder.addEditText("App ID");
        inputs[0].setInputType(InputType.TYPE_CLASS_NUMBER);
        if (NekoXConfig.customAppId != 0 && (NekoXConfig.customApi == API_TYPE_CUSTOM || NekoXConfig.customApi == 3)) {
            inputs[0].setText(String.valueOf(NekoXConfig.customAppId));
        }

        inputs[1] = builder.addEditText("App Hash");
        inputs[1].setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            inputs[1].setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        if (!TextUtils.isEmpty(NekoXConfig.customAppHash) && (NekoXConfig.customApi == API_TYPE_CUSTOM || NekoXConfig.customApi == 3)) {
            inputs[1].setText(NekoXConfig.customAppHash);
        }

        if (useApiType.get() != API_TYPE_CUSTOM) {
            for (EditText input : inputs) {
                input.setVisibility(View.GONE);
            }
        }

        builder.addCancelButton();
        builder.addButton(getString(R.string.Set), true, (it) -> {
            int targetType = useApiType.get();

            if (targetType == API_TYPE_CUSTOM) {
                String appIdStr = inputs[0].getText().toString().trim();
                String appHashStr = inputs[1].getText().toString().trim();

                boolean isAppIdEmpty = appIdStr.isEmpty();
                boolean isAppHashEmpty = appHashStr.isEmpty();

                if (isAppIdEmpty && isAppHashEmpty) {
                    AndroidUtil.setPushService(true);
                    PushListenerController.reconcilePushRegistration();
                    resetCustomApi();
                    saveCustomApiAndRestart(context);
                    return Unit.INSTANCE;
                }

                if (isAppIdEmpty) {
                    AndroidUtil.showInputError(inputs[0]);
                    return Unit.INSTANCE;
                }
                try {
                    if (Integer.parseInt(appIdStr) <= 0) {
                        AndroidUtil.showInputError(inputs[0]);
                        return Unit.INSTANCE;
                    }
                } catch (NumberFormatException e) {
                    AndroidUtil.showInputError(inputs[0]);
                    return Unit.INSTANCE;
                }

                if (isAppHashEmpty || !appHashStr.matches("[0-9a-fA-F]{32}")) {
                    AndroidUtil.showInputError(inputs[1]);
                    return Unit.INSTANCE;
                }

                if (!storeCustomHash(appHashStr)) {
                    inputs[1].setError(getString(R.string.MediaFeedCredentialSaveError));
                    return Unit.INSTANCE;
                }
                NekoXConfig.customApi = API_TYPE_CUSTOM;
                NekoXConfig.customAppId = Integer.parseInt(appIdStr);
                NekoXConfig.customAppHash = appHashStr;

                AndroidUtil.setPushService(false);
            } else if (targetType == API_TYPE_OFFICIAL) {
                NekoXConfig.customApi = API_TYPE_OFFICIAL;
                NekoXConfig.customAppId = OFFICIAL_APP_ID;
                NekoXConfig.customAppHash = OFFICIAL_APP_HASH;
                AndroidUtil.setPushService(true);
            } else {
                AndroidUtil.setPushService(true);
                resetCustomApi();
            }

            PushListenerController.reconcilePushRegistration();
            saveCustomApiAndRestart(context);
            return Unit.INSTANCE;
        });
        builder.show();
    }

    private static void resetCustomApi() {
        NekoXConfig.customApi = API_TYPE_DEFAULT;
        NekoXConfig.customAppId = 0;
        NekoXConfig.customAppHash = "";
    }

    private static void saveCustomApiAndRestart(Context context) {
        NekoXConfig.saveCustomApi();
        AlertDialog restart = new AlertDialog(context, 0);
        restart.setTitle(getString(R.string.NiagramX));
        restart.setMessage(getString(R.string.RestartAppToTakeEffect));
        restart.setPositiveButton(getString(R.string.OK), (__, ___) ->
                AppRestartHelper.triggerRebirth(context, new Intent(context, LaunchActivity.class)));
        restart.show();
    }

}
