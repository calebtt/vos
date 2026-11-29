package com.vos.actuator;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.vos.actuator.vault.OwnerVault;
import com.vos.actuator.vault.VaultEntry;
import java.util.List;

/**
 * Actuator-owned Owner Vault manager ({@code docs/design/modern-computer-use-and-vault.md}).
 *
 * <p>Security properties:
 * <ul>
 *   <li>{@code FLAG_SECURE}: never captured, mirrored, or uploaded (§5.8).</li>
 *   <li>{@code android:exported="false"}: reachable only from inside {@code com.vos.actuator}
 *       (zero new exported attack surface).</li>
 *   <li>{@code setFilterTouchesWhenObscured(true)} on every input and button (anti-tapjacking).</li>
 *   <li>Displays only redacted {@link VaultEntry.Handle} metadata — never prints or logs raw
 *       passwords or TOTP seeds.</li>
 * </ul>
 */
public final class VaultActivity extends Activity {
    private OwnerVault vault;
    private LinearLayout listContainer;
    private TextView status;
    private EditText idInput;
    private EditText labelInput;
    private EditText pkgInput;
    private EditText domainInput;
    private EditText userInput;
    private EditText passInput;
    private EditText totpInput;
    private CheckBox bioCheck;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        vault = ((ActuatorApp) getApplication()).ownerVault();

        int pad = Math.round(12 * getResources().getDisplayMetrics().density);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setFitsSystemWindows(true);

        TextView header = new TextView(this);
        header.setText(R.string.vault_header);
        header.setTextSize(18);
        root.addView(header);

        TextView subtitle = new TextView(this);
        subtitle.setText(R.string.vault_subtitle);
        subtitle.setTextColor(Color.GRAY);
        subtitle.setPadding(0, 0, 0, pad);
        root.addView(subtitle);

        idInput = field(R.string.vault_id_hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        labelInput = field(R.string.vault_label_hint, InputType.TYPE_CLASS_TEXT);
        pkgInput = field(R.string.vault_pkg_hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        domainInput = field(R.string.vault_domain_hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        userInput = field(R.string.vault_user_hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        passInput = field(R.string.vault_pass_hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        totpInput = field(R.string.vault_totp_hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        bioCheck = new CheckBox(this);
        bioCheck.setText(R.string.vault_require_biometric);
        bioCheck.setFilterTouchesWhenObscured(true);

        Button saveBtn = new Button(this);
        saveBtn.setText(R.string.vault_save);
        saveBtn.setFilterTouchesWhenObscured(true);
        saveBtn.setOnClickListener(v -> saveEntry());

        status = new TextView(this);
        status.setPadding(0, pad / 2, 0, pad / 2);

        TextView listHeader = new TextView(this);
        listHeader.setText(R.string.vault_saved_header);
        listHeader.setTextSize(15);
        listHeader.setPadding(0, pad, 0, pad / 2);

        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);

        root.addView(idInput);
        root.addView(labelInput);
        root.addView(pkgInput);
        root.addView(domainInput);
        root.addView(userInput);
        root.addView(passInput);
        root.addView(totpInput);
        root.addView(bioCheck);
        root.addView(saveBtn);
        root.addView(status);
        root.addView(listHeader);
        root.addView(listContainer);

        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
        refreshList();
    }

    private EditText field(int hintRes, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hintRes);
        e.setInputType(inputType);
        e.setSingleLine(true);
        e.setFilterTouchesWhenObscured(true);
        return e;
    }

    private void saveEntry() {
        try {
            String id = idInput.getText().toString().trim();
            String label = labelInput.getText().toString().trim();
            String pkg = pkgInput.getText().toString().trim();
            String domain = domainInput.getText().toString().trim();
            String user = userInput.getText().toString().trim();
            String pass = passInput.getText().toString();
            String totp = totpInput.getText().toString().trim();

            boolean isLogin = !pass.isEmpty() || !totp.isEmpty();
            VaultEntry.Category cat = isLogin ? VaultEntry.Category.LOGIN : VaultEntry.Category.PROFILE;
            VaultEntry.Sensitivity sens = isLogin
                    ? VaultEntry.Sensitivity.LOGIN_SECRET : VaultEntry.Sensitivity.PII;

            VaultEntry.Builder b = VaultEntry.builder(id, cat, label, sens)
                    .requireBiometric(bioCheck.isChecked())
                    .updatedAtMs(System.currentTimeMillis());
            if (!pkg.isEmpty()) {
                b.bindPackage(pkg);
            }
            if (!domain.isEmpty()) {
                b.bindDomain(domain);
            }
            if (!user.isEmpty()) {
                b.publicField("username", user);
            }
            if (!pass.isEmpty()) {
                b.secretField("password", pass);
            }
            if (!totp.isEmpty()) {
                b.secretField("totp_secret", totp);
            }
            vault.put(b.build(), "vault_activity");
            idInput.setText("");
            labelInput.setText("");
            pkgInput.setText("");
            domainInput.setText("");
            userInput.setText("");
            passInput.setText("");
            totpInput.setText("");
            bioCheck.setChecked(false);
            status.setText(R.string.vault_saved_ok);
            refreshList();
        } catch (Exception e) {
            status.setText(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private void refreshList() {
        listContainer.removeAllViews();
        List<VaultEntry.Handle> handles = vault.listDirectory();
        if (handles.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.vault_empty);
            empty.setTextColor(Color.GRAY);
            listContainer.addView(empty);
            return;
        }
        int pad = Math.round(6 * getResources().getDisplayMetrics().density);
        for (VaultEntry.Handle h : handles) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, pad, 0, pad);

            TextView info = new TextView(this);
            info.setText(h.label + " (" + h.ref + ")\n"
                    + "fields: " + String.join(", ", h.fieldNames)
                    + (h.boundPackages.isEmpty() ? "" : "\npkg: " + String.join(", ", h.boundPackages))
                    + (h.boundDomains.isEmpty() ? "" : "\ndomain: " + String.join(", ", h.boundDomains)));
            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button del = new Button(this);
            del.setText(R.string.vault_delete);
            del.setFilterTouchesWhenObscured(true);
            del.setOnClickListener(v -> {
                vault.delete(h.id, "vault_activity");
                refreshList();
            });
            row.addView(del);
            listContainer.addView(row);
        }
    }
}
