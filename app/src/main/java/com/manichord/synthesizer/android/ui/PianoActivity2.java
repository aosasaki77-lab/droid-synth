package com.manichord.synthesizer.android.ui;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import android.annotation.TargetApi;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.SharedPreferences.OnSharedPreferenceChangeListener;
import android.database.Cursor;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.preference.PreferenceManager;
import android.provider.OpenableColumns;
import android.view.Menu;
import android.view.MenuItem;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.AdapterView;
import android.widget.AdapterView.OnItemSelectedListener;
import android.widget.Toast;
import com.manichord.synthesizer.R;
import com.manichord.synthesizer.android.widgets.keyboard.KeyboardSpec;
import com.manichord.synthesizer.android.widgets.keyboard.KeyboardView;
import com.manichord.synthesizer.android.widgets.keyboard.ScrollStripView;
import com.manichord.synthesizer.android.widgets.knob.KnobListener;
import com.manichord.synthesizer.android.widgets.knob.KnobView;
import com.manichord.synthesizer.core.SynthActivity;
import com.manichord.synthesizer.core.midi.MidiAdapter;
import com.manichord.synthesizer.core.midi.MidiListener;

public class PianoActivity2 extends SynthActivity implements OnSharedPreferenceChangeListener {
    private static final int VALUE_ENCODER = 64, RESONANCE_DIAL = 71, PITCH_DIAL = 80, EDIT_DIAL = 82;
    private int currentChannel = 0, currentDial;
    private Intent requestFileIntent;
    private Thread midiPlayThread;
    private volatile boolean isMidiPlaying = false;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.piano2);
        keyboard_ = (KeyboardView)findViewById(R.id.piano);
        ((ScrollStripView)findViewById(R.id.scrollstrip)).bindKeyboard(keyboard_);
        cutoffKnob_ = (KnobView)findViewById(R.id.cutoffKnob);
        resonanceKnob_ = (KnobView)findViewById(R.id.resonanceKnob);
        overdriveKnob_ = (KnobView)findViewById(R.id.overdriveKnob);
        presetSpinner_ = (Spinner)findViewById(R.id.presetSpinner);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.HONEYCOMB_MR1) setupUsbMidi(getIntent());
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.synth_menu, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.settings) {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        } else if (id == R.id.load) {
            if (isMidiPlaying) {
                stopMidiPlayback();
                Toast.makeText(this, "MIDI停止", Toast.LENGTH_SHORT).show();
                return true;
            }
            requestFileIntent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            startActivityForResult(requestFileIntent, 0);
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private String getFileName(Uri uri) {
        String res = null;
        if ("content".equals(uri.getScheme())) {
            try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (i >= 0) res = c.getString(i);
                }
            } catch (Exception ignored) {}
        }
        if (res == null) {
            res = uri.getPath();
            int cut = res != null ? res.lastIndexOf('/') : -1;
            if (cut != -1) res = res.substring(cut + 1);
        }
        return res != null ? res.toLowerCase() : "";
    }

    @Override
    public void onActivityResult(int req, int res, Intent data) {
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            InputStream is = getContentResolver().openInputStream(uri);
            if (is == null) return;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int n;
            while ((n = is.read(tmp)) != -1) buf.write(tmp, 0, n);
            is.close();
            byte[] bytes = buf.toByteArray();
            String name = getFileName(uri);
            boolean isMidi = name.endsWith(".mid") || name.endsWith(".midi") ||
                (bytes.length >= 4 && bytes[0] == 'M' && bytes[1] == 'T' && bytes[2] == 'h' && bytes[3] == 'd');
            if (isMidi) {
                startMidiPlayback(bytes);
            } else if (synthesizerService_ != null && bytes.length >= 4104) {
                synthesizerService_.loadPatchBank(bytes);
                loadPatchNameListUI();
                Toast.makeText(this, "SYX読込完了", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "読込失敗", Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, "読込エラー", Toast.LENGTH_SHORT).show();
        }
    }

    private static class MidiEvent {
        long tick;
        int type, tempo;
        byte[] data;
    }

    private void stopMidiPlayback() {
        isMidiPlaying = false;
        if (midiPlayThread != null) {
            midiPlayThread.interrupt();
            midiPlayThread = null;
        }
        if (synthesizerService_ != null) {
            for (int n = 0; n < 128; n++) synthesizerService_.sendRawMidi(new byte[]{(byte)0x80, (byte)n, 0});
        }
    }

    private void startMidiPlayback(final byte[] smf) {
        stopMidiPlayback();
        final List<MidiEvent> events = new ArrayList<MidiEvent>();
        final int division;
        try {
            int tracks = ((smf[10] & 0xFF) << 8) | (smf[11] & 0xFF);
            division = ((smf[12] & 0xFF) << 8) | (smf[13] & 0xFF);
            int pos = 14;
            for (int t = 0; t < tracks && pos + 8 <= smf.length; t++) {
                if (smf[pos] != 'M' || smf[pos+1] != 'T' || smf[pos+2] != 'r' || smf[pos+3] != 'k') break;
                int len = ((smf[pos+4] & 0xFF) << 24) | ((smf[pos+5] & 0xFF) << 16) | ((smf[pos+6] & 0xFF) << 8) | (smf[pos+7] & 0xFF);
                pos += 8;
                int end = Math.min(pos + len, smf.length);
                long tick = 0;
                int run = 0;
                while (pos < end) {
                    long d = 0;
                    while (pos < end) {
                        int b = smf[pos++] & 0xFF;
                        d = (d << 7) | (b & 0x7F);
                        if ((b & 0x80) == 0) break;
                    }
                    tick += d;
                    if (pos >= end) break;
                    int st = smf[pos] & 0xFF;
                    if ((st & 0x80) != 0) {
                        pos++;
                        if (st < 0xF0) run = st;
                    } else st = run;
                    if (st == 0xFF) {
                        if (pos >= end) break;
                        int mt = smf[pos++] & 0xFF, ml = 0;
                        while (pos < end) {
                            int b = smf[pos++] & 0xFF;
                            ml = (ml << 7) | (b & 0x7F);
                            if ((b & 0x80) == 0) break;
                        }
                        if (mt == 0x51 && ml == 3 && pos + 3 <= end) {
                            MidiEvent ev = new MidiEvent();
                            ev.tick = tick;
                            ev.type = 1;
                            ev.tempo = ((smf[pos] & 0xFF) << 16) | ((smf[pos+1] & 0xFF) << 8) | (smf[pos+2] & 0xFF);
                            events.add(ev);
                        }
                        pos += ml;
                    } else if (st == 0xF0 || st == 0xF7) {
                        int sl = 0;
                        while (pos < end) {
                            int b = smf[pos++] & 0xFF;
                            sl = (sl << 7) | (b & 0x7F);
                            if ((b & 0x80) == 0) break;
                        }
                        pos += sl;
                    } else {
                        int cmd = st & 0xF0;
                        if (cmd == 0xC0 || cmd == 0xD0) {
                            if (pos < end) pos++;
                        } else if (cmd == 0x80 || cmd == 0x90 || cmd == 0xA0 || cmd == 0xB0 || cmd == 0xE0) {
                            if (pos + 1 < end) {
                                int d1 = smf[pos++] & 0xFF, d2 = smf[pos++] & 0xFF;
                                if (cmd == 0x80 || cmd == 0x90) {
                                    MidiEvent ev = new MidiEvent();
                                    ev.tick = tick;
                                    ev.type = 0;
                                    ev.data = new byte[]{(byte)cmd, (byte)d1, (byte)d2};
                                    events.add(ev);
                                }
                            }
                        }
                    }
                }
                pos = end;
            }
        } catch (Exception e) {
            Toast.makeText(this, "MIDI解析エラー", Toast.LENGTH_SHORT).show();
            return;
        }
        if (events.isEmpty()) {
            Toast.makeText(this, "音符なし", Toast.LENGTH_SHORT).show();
            return;
        }
        Collections.sort(events, new Comparator<MidiEvent>() {
            public int compare(MidiEvent a, MidiEvent b) { return Long.compare(a.tick, b.tick); }
        });
        isMidiPlaying = true;
        Toast.makeText(this, "MIDI再生開始（停止は再度Load）", Toast.LENGTH_SHORT).show();
        midiPlayThread = new Thread(new Runnable() {
            public void run() {
                int tempo = 500000;
                long last = 0, startNs = System.nanoTime();
                double us = 0;
                for (MidiEvent ev : events) {
                    if (!isMidiPlaying) break;
                    long dt = ev.tick - last;
                    if (dt > 0) {
                        us += (dt * (double)tempo) / division;
                        long ms = ((startNs + (long)(us * 1000.0)) - System.nanoTime()) / 1000000L;
                        if (ms > 1) {
                            try { Thread.sleep(ms); } catch (InterruptedException e) { break; }
                        }
                    }
                    last = ev.tick;
                    if (!isMidiPlaying) break;
                    if (ev.type == 1) tempo = ev.tempo;
                    else if (ev.type == 0 && synthesizerService_ != null) synthesizerService_.sendRawMidi(ev.data);
                }
                isMidiPlaying = false;
                runOnUiThread(new Runnable() {
                    public void run() { Toast.makeText(PianoActivity2.this, "MIDI再生終了", Toast.LENGTH_SHORT).show(); }
                });
            }
        });
        midiPlayThread.start();
    }

    @Override
    protected void onDestroy() {
        stopMidiPlayback();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.HONEYCOMB_MR1) unregisterReceiver(usbReceiver_);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        prefs.registerOnSharedPreferenceChangeListener(this);
        onSharedPreferenceChanged(prefs, "keyboard_type");
        onSharedPreferenceChanged(prefs, "vel_sens");
        onSharedPreferenceChanged(prefs, "midi_channel");
    }

    @Override
    protected void onPause() {
        super.onPause();
        PreferenceManager.getDefaultSharedPreferences(this).unregisterOnSharedPreferenceChangeListener(this);
    }

    public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
        if (key.equals("keyboard_type")) {
            keyboard_.setKeyboardSpec(KeyboardSpec.make(prefs.getString(key, "2row")));
        } else if (key.equals("vel_sens") || key.equals("vel_avg")) {
            keyboard_.setVelocitySensitivity(prefs.getFloat("vel_sens", 0.5f), prefs.getFloat("vel_avg", 64));
        } else if (key.equals("midi_channel")) {
            currentChannel = Integer.parseInt(prefs.getString(key, "0"));
            if (synthesizerService_ != null) synthesizerService_.setCurrentChannel(currentChannel);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) { connectUsbFromIntent(intent); }

    boolean connectUsbMidi(UsbDevice device) {
        if (synthesizerService_ != null) return synthesizerService_.connectUsbMidi(device);
        usbDevicePending_ = device;
        return true;
    }

    @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
    boolean connectUsbFromIntent(Intent intent) {
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            return connectUsbMidi((UsbDevice)intent.getParcelableExtra(UsbManager.EXTRA_DEVICE));
        }
        return false;
    }

    @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
    void setupUsbMidi(Intent intent) {
        permissionIntent_ = PendingIntent.getBroadcast(this, 0, new Intent("com.levien.synthesizer.USB_PERSMISSION"), PendingIntent.FLAG_IMMUTABLE);
        IntentFilter filter = new IntentFilter("com.levien.synthesizer.USB_PERSMISSION");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(usbReceiver_, filter, RECEIVER_EXPORTED);
        else registerReceiver(usbReceiver_, filter);
        connectUsbFromIntent(intent);
    }

    BroadcastReceiver usbReceiver_ = new BroadcastReceiver() {
        @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
        public void onReceive(Context context, Intent intent) {
            if ("com.levien.synthesizer.USB_PERSMISSION".equals(intent.getAction())) {
                synchronized (this) {
                    UsbDevice device = (UsbDevice)intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connectUsbMidi(device);
                    permissionRequestPending_ = false;
                }
            }
        }
    };

    public void sendMidiBytes(byte[] buf) {
        if (synthesizerService_ != null) synthesizerService_.sendRawMidi(buf);
    }

    @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
    protected void onSynthConnected() {
        final MidiListener synthMidi = synthesizerService_.getMidiListener();
        keyboard_.setMidiListener(synthMidi);
        cutoffKnob_.setKnobListener(new KnobListener() { public void onKnobChanged(double v) { synthMidi.onController(0, 1, (int)Math.round(v * 127)); } });
        resonanceKnob_.setKnobListener(new KnobListener() { public void onKnobChanged(double v) { synthMidi.onController(0, 2, (int)Math.round(v * 127)); } });
        overdriveKnob_.setKnobListener(new KnobListener() { public void onKnobChanged(double v) { synthMidi.onController(0, 3, (int)Math.round(v * 127)); } });
        synthesizerService_.setMidiListener(new MidiAdapter() {
            public void onNoteOn(final int ch, final int note, final int vel) {
                runOnUiThread(new Runnable() { public void run() { keyboard_.onNote(note, vel); } });
            }
            public void onNoteOff(final int ch, final int note, final int vel) {
                runOnUiThread(new Runnable() { public void run() { keyboard_.onNote(note, 0); } });
            }
            public void onController(final int ch, final int cc, final int val) {
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (cc == PITCH_DIAL) { cutoffKnob_.setValue(val / 127.0); synthMidi.onController(0, 1, val); }
                        else if (cc == RESONANCE_DIAL) { resonanceKnob_.setValue(val / 127.0); synthMidi.onController(0, 2, val); }
                        else if (cc == EDIT_DIAL) { overdriveKnob_.setValue(val / 127.0); synthMidi.onController(0, 3, val); }
                        else if (cc == 98) currentDial = val;
                        else if (cc == 97 && currentDial == VALUE_ENCODER) presetSpinner_.setSelection(presetSpinner_.getSelectedItemPosition() - 1);
                        else if (cc == 96 && currentDial == VALUE_ENCODER) presetSpinner_.setSelection(presetSpinner_.getSelectedItemPosition() + 1);
                    }
                });
            }
            @Override
            public void onProgramChange(final int ch, final int prog) {
                runOnUiThread(new Runnable() { public void run() { if (prog < 32) presetSpinner_.setSelection(prog); } });
            }
        });
        if (presetSpinner_.getAdapter() == null) loadPatchNameListUI();
        presetSpinner_.setOnItemSelectedListener(new OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, android.view.View v, int pos, long id) {}
            public void onNothingSelected(AdapterView<?> p) {}
        });
        if (usbDevicePending_ != null) {
            synthesizerService_.connectUsbMidi(usbDevicePending_);
            usbDevicePending_ = null;
        } else {
            UsbDevice device = synthesizerService_.usbDeviceNeedsPermission();
            if (device != null) {
                synchronized (usbReceiver_) {
                    if (!permissionRequestPending_) {
                        permissionRequestPending_ = true;
                        ((UsbManager)getSystemService(Context.USB_SERVICE)).requestPermission(device, permissionIntent_);
                    }
                }
            }
        }
    }

    private void loadPatchNameListUI() {
        ArrayAdapter<CharSequence> adapter = new ArrayAdapter<CharSequence>(this, android.R.layout.simple_spinner_item, synthesizerService_.getPatchNames());
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        presetSpinner_.setAdapter(adapter);
    }

    protected void onSynthDisconnected() { synthesizerService_.setMidiListener(null); }

    private KeyboardView keyboard_;
    private KnobView cutoffKnob_, resonanceKnob_, overdriveKnob_;
    private Spinner presetSpinner_;
    private PendingIntent permissionIntent_;
    private boolean permissionRequestPending_;
    private UsbDevice usbDevicePending_;
}
