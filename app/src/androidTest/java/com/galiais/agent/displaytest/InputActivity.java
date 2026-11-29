package com.galiais.agent.displaytest;

import android.app.Activity;
import android.os.Bundle;
import android.text.TextWatcher;
import android.text.Editable;
import android.widget.EditText;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

public class InputActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        EditText input = new EditText(this);
        input.setShowSoftInputOnFocus(false);
        setContentView(input);
        input.requestFocus();
        String name = "display-" + getDisplay().getDisplayId();
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable value) {
                try (FileOutputStream file = openFileOutput(name, MODE_PRIVATE)) {
                    file.write(value.toString().getBytes(StandardCharsets.UTF_8));
                } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
            }
        });
        input.setText("");
    }
}
