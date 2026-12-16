package app.pocketoverlay;

import android.content.Context;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;

final class AppText {
    private AppText() {}

    static final class Label extends TextView {
        Label(Context context) { super(context); }
    }

    static final class Action extends Button {
        Action(Context context) { super(context); }
    }

    static final class Check extends CheckBox {
        Check(Context context) { super(context); }
    }

    static final class Toggle extends Switch {
        Toggle(Context context) { super(context); }
    }

    static final class Field extends EditText {
        Field(Context context) { super(context); }
    }
}
