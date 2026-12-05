/*
 * Copyright 2012 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.manichord.synthesizer.android.ui;

import java.io.InputStream;
import java.util.List;

import android.annotation.TargetApi;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.SharedPreferences.OnSharedPreferenceChangeListener;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.preference.PreferenceManager;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.AdapterView.OnItemSelectedListener;
import android.widget.ArrayAdapter;
import android.widget.Spinner;

import com.manichord.synthesizer.R;
import com.manichord.synthesizer.android.widgets.keyboard.KeyboardSpec;
import com.manichord.synthesizer.android.widgets.keyboard.KeyboardView;
import com.manichord.synthesizer.android.widgets.keyboard.ScrollStripView;
import com.manichord.synthesizer.android.widgets.knob.KnobListener;
import com.manichord.synthesizer.android.widgets.knob.KnobView;
import com.manichord.synthesizer.core.midi.MidiAdapter;
import com.manichord.synthesizer.core.midi.MidiListener;

/**
 * Activity for simply playing the piano.
 * This version is hacked up to send MIDI to the C++ engine. This needs to
 * be refactored to make it cleaner.
 */
public class PianoActivity2 extends SynthActivity implements OnSharedPreferenceChangeListener {
  private static final int VALUE_ENCODER  = 64;
  private static final int RESONANCE_DIAL  = 71;
  private static final int PITCH_DIAL  = 80;
  private static final int EDIT_DIAL  = 82;

  private int currentChannel = 0;
  private int currentDial;

  private Intent requestFileIntent;
  private ParcelFileDescriptor inputPFD;

  private static String TAG = PianoActivity2.class.toString();

  @Override
  public void onCreate(Bundle savedInstanceState) {
    Log.d("synth", "activity onCreate " + getIntent());
    super.onCreate(savedInstanceState);
    
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    setContentView(R.layout.piano2);

    keyboard_ = (KeyboardView)findViewById(R.id.piano);
    ScrollStripView scrollStrip_ = (ScrollStripView)findViewById(R.id.scrollstrip);
    scrollStrip_.bindKeyboard(keyboard_);
    cutoffKnob_ = (KnobView)findViewById(R.id.cutoffKnob);
    resonanceKnob_ = (KnobView)findViewById(R.id.resonanceKnob);
    overdriveKnob_ = (KnobView)findViewById(R.id.overdriveKnob);
    presetSpinner_ = (Spinner)findViewById(R.id.presetSpinner);

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.HONEYCOMB_MR1) {
      setupUsbMidi(getIntent());
    }
  }

  @Override
  public boolean onCreateOptionsMenu(Menu menu) {
    getMenuInflater().inflate(R.menu.synth_menu, menu);
    return true;
  }

  @Override
  public boolean onOptionsItemSelected(MenuItem item) {
    int itemId = item.getItemId();
    if (itemId == R.id.settings) {
      startActivity(new Intent(this, SettingsActivity.class));
      return true;
    } else if (itemId == R.id.load) {
      requestFileIntent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
      requestFileIntent.addCategory(Intent.CATEGORY_OPENABLE);
      requestFileIntent.setType("*/*");
      requestFile();
      return true;
    } else {
      return super.onOptionsItemSelected(item);
    }
  }

  protected void requestFile() {
    startActivityForResult(requestFileIntent, 0);
  }

  @Override
  public void onActivityResult(int requestCode, int resultCode,
                               Intent returnIntent) {
    // If the selection didn't work
    if (resultCode != RESULT_OK) {
      Log.w(TAG, "invalid result code:"+resultCode);
    } else {
      // Get the file's content URI from the incoming Intent
      Uri returnUri = returnIntent.getData();
        try {
          InputStream patchIs =
                  getContentResolver().openInputStream(returnUri);
          byte[] patchData = new byte[4104];
          patchIs.read(patchData);
          Log.d(TAG, "syx read from url");
          if (synthesizerService_ != null) {
             synthesizerService_.loadPatchBank(patchData);
            Log.d(TAG, "Loaded Patches");
            // reload patch names dropdown
            loadPatchNameListUI();
          } else {
            Log.e(TAG, "missing Synth Service, cannot load patch bank");
          }
        } catch (Exception e) {
        Log.e(TAG, "error reading", e);
      }
    }
  }

  @Override
  protected void onDestroy() {
    Log.d(TAG, "activity onDestroy");
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.HONEYCOMB_MR1) {
      unregisterReceiver(usbReceiver_);
    }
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
    SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
    prefs.unregisterOnSharedPreferenceChangeListener(this);

  }

  public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
    if (key.equals("keyboard_type")) {
      String keyboardType = prefs.getString(key, "2row");
      keyboard_.setKeyboardSpec(KeyboardSpec.make(keyboardType));
    } else if (key.equals("vel_sens") || key.equals("vel_avg")) {
      float velSens = prefs.getFloat("vel_sens", 0.5f);
      float velAvg = prefs.getFloat("vel_avg", 64);
      keyboard_.setVelocitySensitivity(velSens, velAvg);
    } else if (key.equals("midi_channel")) {
      currentChannel = Integer.parseInt(prefs.getString(key, "0"));
      if (synthesizerService_ != null) {
        synthesizerService_.setCurrentChannel(currentChannel);
      } else {
        Log.d("PianoActivity2", "cannot set current channel no Synth service");
      }
      Log.d("PianoActivity2", "set current channel:" + currentChannel);
    }
  }

  @Override
  protected void onNewIntent(Intent intent) {
    Log.d(TAG, "activity onNewIntent " + intent);
    connectUsbFromIntent(intent);
  }

  boolean connectUsbMidi(UsbDevice device) {
    if (synthesizerService_ != null) {
      return synthesizerService_.connectUsbMidi(device);
    }
    usbDevicePending_ = device;
    return true;
  }

  @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
  boolean connectUsbFromIntent(Intent intent) {
    if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
      UsbDevice device = (UsbDevice)intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
      return connectUsbMidi(device);
    } else {
      return false;
    }
  }

  @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
  void setupUsbMidi(Intent intent) {
    permissionIntent_ = PendingIntent.getBroadcast(this, 0, new Intent(
            ACTION_USB_PERMISSION), PendingIntent.FLAG_IMMUTABLE);
    IntentFilter filter = new IntentFilter();
    filter.addAction(ACTION_USB_PERMISSION);
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      registerReceiver(usbReceiver_, filter, RECEIVER_EXPORTED);
    } else {
      registerReceiver(usbReceiver_, filter);
    }
    connectUsbFromIntent(intent);
  }

  private static final String ACTION_USB_PERMISSION = "com.levien.synthesizer.USB_PERSMISSION";
  BroadcastReceiver usbReceiver_ = new BroadcastReceiver() {
    @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
    public void onReceive(Context context, Intent intent) {
      String action = intent.getAction();
      if (ACTION_USB_PERMISSION.equals(action)) {
        synchronized (this) {
          UsbDevice device = (UsbDevice)intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
          if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
            connectUsbMidi(device);
          } else {
            Log.d(TAG, "permission denied for device " + device);
          }
          permissionRequestPending_ = false;
        }
      }
    }
  };

  public void sendMidiBytes(byte[] buf) {
    // TODO: in future we'll want to reflect MIDI to UI (knobs turn, keys press)
    if (synthesizerService_ != null) {
      synthesizerService_.sendRawMidi(buf);
    }
  }

  @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
  protected void onSynthConnected() {
    final MidiListener synthMidi = synthesizerService_.getMidiListener();
    //piano_.bindTo(synthMidi);
    keyboard_.setMidiListener(synthMidi);

    cutoffKnob_.setKnobListener(new KnobListener() {
      public void onKnobChanged(double newValue) {
        int value = (int)Math.round(newValue * 127);
        synthMidi.onController(0, 1, value);
      }
    });
    resonanceKnob_.setKnobListener(new KnobListener() {
      public void onKnobChanged(double newValue) {
        int value = (int)Math.round(newValue * 127);
        synthMidi.onController(0, 2, value);
      }
    });
    overdriveKnob_.setKnobListener(new KnobListener() {
      public void onKnobChanged(double newValue) {
        int value = (int)Math.round(newValue * 127);
        synthMidi.onController(0, 3, value);
      }
    });

    // Connect controller changes to knob views
    synthesizerService_.setMidiListener(new MidiAdapter() {
      public void onNoteOn(final int channel, final int note, final int velocity) {
        Log.d("MAKS","NoteON:"+channel+"-"+note+":"+velocity);
        runOnUiThread(new Runnable() {
          public void run() {
            keyboard_.onNote(note, velocity);
          }
        });
      }

      public void onNoteOff(final int channel, final int note, final int velocity) {
        runOnUiThread(new Runnable() {
          public void run() {
            keyboard_.onNote(note, 0);
          }
        });
      }

      public void onController(final int channel, final int cc, final int value) {
        runOnUiThread(new Runnable() {
          public void run() {
            if (cc == PITCH_DIAL) {
              cutoffKnob_.setValue(value * (1.0 / 127));
              synthMidi.onController(0, 1, value);
            } else if (cc == RESONANCE_DIAL) {
              resonanceKnob_.setValue(value * (1.0 / 127));
              synthMidi.onController(0, 2, value);
            } else if (cc == EDIT_DIAL) {
              overdriveKnob_.setValue(value * (1.0 / 127));
              synthMidi.onController(0, 3, value);
            } else if (cc == 98) {
              currentDial = value;
            } else if (cc == 97) {
              switch (currentDial) {
                case VALUE_ENCODER:
                  int currentPos =  presetSpinner_.getSelectedItemPosition();
                  presetSpinner_.setSelection(currentPos-1);
                  break;
              }
            } else if (cc == 96) {
              switch (currentDial) {
                case VALUE_ENCODER:
                  int currentPos =  presetSpinner_.getSelectedItemPosition();
                  presetSpinner_.setSelection(currentPos+1);
                  break;
              }
            }
          }
        });
      }

      @Override
      public void onProgramChange(final int channel, final int program) {
        // Log.d(TAG, "onProgramChange: chan"+channel+" prog:"+program);
          runOnUiThread(new Runnable() {
            public void run() {
              if (program < 32) {
                presetSpinner_.setSelection(program);
              } else {
                Log.i(TAG, "out of range Program change:"+program);
              }
            }
          });
        }
    });

    // Populate patch names (note: we could update an existing list rather than
    // creating a new adapter, but it probably wouldn't save all that much).
    if (presetSpinner_.getAdapter() == null) {
      // Only set it once, which is a workaround that allows the preset
      // selection to persist for onCreate lifetime. Of course, it should
      // be persisted for real, instead.
      loadPatchNameListUI();
    }

    presetSpinner_.setOnItemSelectedListener(new OnItemSelectedListener() {
      public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
        synthesizerService_.getMidiListener().onProgramChange(0, position);
      }
      public void onNothingSelected(AdapterView<?> parent) {
      }
    });

    // Handle any pending USB device events
    if (usbDevicePending_ != null) {
      synthesizerService_.connectUsbMidi(usbDevicePending_);
      usbDevicePending_ = null;
    } else {
      UsbDevice device = synthesizerService_.usbDeviceNeedsPermission();
      if (device != null) {
        synchronized (usbReceiver_) {
          if (!permissionRequestPending_) {
            permissionRequestPending_ = true;
            UsbManager usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
            usbManager.requestPermission(device, permissionIntent_);
          }
        }
      }
    }
  }

  private void loadPatchNameListUI() {
    List<String> patchNames = synthesizerService_.getPatchNames();
    ArrayAdapter<String> adapter = new ArrayAdapter<String>(
            PianoActivity2.this, android.R.layout.simple_spinner_item, patchNames);
    adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
    presetSpinner_.setAdapter(adapter);
  }

  protected void onSynthDisconnected() {
    synthesizerService_.setMidiListener(null);
  }

  //private PianoView piano_;
  private KeyboardView keyboard_;
  private KnobView cutoffKnob_;
  private KnobView resonanceKnob_;
  private KnobView overdriveKnob_;
  private Spinner presetSpinner_;
  private PendingIntent permissionIntent_;
  private boolean permissionRequestPending_;
  private UsbDevice usbDevicePending_;
}
  private String getFileName(Uri uri) {
    String result = null;
    if ("content".equals(uri.getScheme())) {
      try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
        if (cursor != null && cursor.moveToFirst()) {
          int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
          if (idx >= 0) result = cursor.getString(idx);
        }
      } catch (Exception ignored) {}
    }
    if (result == null) {
      result = uri.getPath();
      int cut = result != null ? result.lastIndexOf('/') : -1;
      if (cut != -1) result = result.substring(cut + 1);
    }
    return result != null ? result.toLowerCase() : "";
  }

  @Override
  public void onActivityResult(int requestCode, int resultCode, Intent returnIntent) {
    if (resultCode != RESULT_OK || returnIntent == null) return;
    Uri returnUri = returnIntent.getData();
    if (returnUri == null) return;

    try {
      InputStream is = getContentResolver().openInputStream(returnUri);
      if (is == null) return;
      ByteArrayOutputStream buffer = new ByteArrayOutputStream();
      byte[] tmp = new byte[4096];
      int n;
      while ((n = is.read(tmp)) != -1) buffer.write(tmp, 0, n);
      is.close();
      byte[] fileData = buffer.toByteArray();

      String fileName = getFileName(returnUri);
      boolean isMidi = fileName.endsWith(".mid") || fileName.endsWith(".midi") ||
          (fileData.length >= 4 && fileData[0] == 'M' && fileData[1] == 'T' && fileData[2] == 'h' && fileData[3] == 'd');

      if (isMidi) {
        startMidiPlayback(fileData);
      } else {
        if (synthesizerService_ != null && fileData.length >= 4104) {
          synthesizerService_.loadPatchBank(fileData);
          loadPatchNameListUI();
          Toast.makeText(this, "SYX読込完了", Toast.LENGTH_SHORT).show();
        } else {
          Toast.makeText(this, "SYX読込エラー", Toast.LENGTH_SHORT).show();
        }
      }
    } catch (Exception e) {
      Toast.makeText(this, "読込エラー", Toast.LENGTH_SHORT).show();
    }
  }

  private static class MidiEvent {
    long tick;
    int type;
    byte[] data;
    int tempo;
  }

  private void stopMidiPlayback() {
    isMidiPlaying = false;
    if (midiPlayThread != null) {
      midiPlayThread.interrupt();
      midiPlayThread = null;
    }
    if (synthesizerService_ != null) {
      for (int note = 0; note < 128; note++) {
        synthesizerService_.sendRawMidi(new byte[]{(byte)0x80, (byte)note, 0});
      }
    }
  }

  private void startMidiPlayback(final byte[] smf) {
    stopMidiPlayback();
    final List<MidiEvent> events = new ArrayList<MidiEvent>();
    final int division;
    try {
      if (smf.length < 14 || smf[0] != 'M' || smf[1] != 'T' || smf[2] != 'h' || smf[3] != 'd') {
        Toast.makeText(this, "MIDI形式エラー", Toast.LENGTH_SHORT).show();
        return;
      }
      int numTracks = ((smf[10] & 0xFF) << 8) | (smf[11] & 0xFF);
      division = ((smf[12] & 0xFF) << 8) | (smf[13] & 0xFF);
      int pos = 14;

      for (int t = 0; t < numTracks && pos + 8 <= smf.length; t++) {
        if (smf[pos] != 'M' || smf[pos+1] != 'T' || smf[pos+2] != 'r' || smf[pos+3] != 'k') break;
        int trackLen = ((smf[pos+4] & 0xFF) << 24) | ((smf[pos+5] & 0xFF) << 16) |
                       ((smf[pos+6] & 0xFF) << 8) | (smf[pos+7] & 0xFF);
        pos += 8;
        int trackEnd = Math.min(pos + trackLen, smf.length);
        long tick = 0;
        int runningStatus = 0;

        while (pos < trackEnd) {
          long delta = 0;
          while (pos < trackEnd) {
            int b = smf[pos++] & 0xFF;
            delta = (delta << 7) | (b & 0x7F);
            if ((b & 0x80) == 0) break;
          }
          tick += delta;
          if (pos >= trackEnd) break;

          int status = smf[pos] & 0xFF;
          if ((status & 0x80) != 0) {
            pos++;
            if (status < 0xF0) runningStatus = status;
          } else {
            status = runningStatus;
          }

          if (status == 0xFF) {
            if (pos >= trackEnd) break;
            int metaType = smf[pos++] & 0xFF;
            int len = 0;
            while (pos < trackEnd) {
              int b = smf[pos++] & 0xFF;
              len = (len << 7) | (b & 0x7F);
              if ((b & 0x80) == 0) break;
            }
            if (metaType == 0x51 && len == 3 && pos + 3 <= trackEnd) {
              int tempo = ((smf[pos] & 0xFF) << 16) | ((smf[pos+1] & 0xFF) << 8) | (smf[pos+2] & 0xFF);
              MidiEvent ev = new MidiEvent();
              ev.tick = tick;
              ev.type = 1;
              ev.tempo = tempo;
              events.add(ev);
            }
            pos += len;
          } else if (status == 0xF0 || status == 0xF7) {
            int len = 0;
            while (pos < trackEnd) {
              int b = smf[pos++] & 0xFF;
              len = (len << 7) | (b & 0x7F);
              if ((b & 0x80) == 0) break;
            }
            pos += len;
          } else {
            int cmd = status & 0xF0;
            if (cmd == 0xC0 || cmd == 0xD0) {
              if (pos < trackEnd) pos++;
            } else if (cmd == 0x80 || cmd == 0x90 || cmd == 0xA0 || cmd == 0xB0 || cmd == 0xE0) {
              if (pos + 1 < trackEnd) {
                int d1 = smf[pos++] & 0xFF;
                int d2 = smf[pos++] & 0xFF;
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
        pos = trackEnd;
      }
    } catch (Exception e) {
      Toast.makeText(this, "MIDI解析エラー", Toast.LENGTH_SHORT).show();
      return;
    }

    if (events.isEmpty()) {
      Toast.makeText(this, "音符がありません", Toast.LENGTH_SHORT).show();
      return;
    }
    Collections.sort(events, new Comparator<MidiEvent>() {
      @Override
      public int compare(MidiEvent a, MidiEvent b) {
        return Long.compare(a.tick, b.tick);
      }
    });

    isMidiPlaying = true;
    Toast.makeText(this, "MIDI再生開始（停止は再度Load）", Toast.LENGTH_SHORT).show();

    midiPlayThread = new Thread(new Runnable() {
      @Override
      public void run() {
        int currentTempo = 500000;
        long lastTick = 0;
        long startTimeNs = System.nanoTime();
        double elapsedUs = 0;

        for (MidiEvent ev : events) {
          if (!isMidiPlaying) break;
          long deltaTicks = ev.tick - lastTick;
          if (deltaTicks > 0) {
            elapsedUs += (deltaTicks * (double)currentTempo) / division;
            long targetNs = startTimeNs + (long)(elapsedUs * 1000.0);
            long waitMs = (targetNs - System.nanoTime()) / 1000000L;
            if (waitMs > 1) {
              try {
                Thread.sleep(waitMs);
              } catch (InterruptedException e) {
                break;
              }
            }
          }
          lastTick = ev.tick;
          if (!isMidiPlaying) break;

          if (ev.type == 1) {
            currentTempo = ev.tempo;
          } else if (ev.type == 0 && synthesizerService_ != null) {
            synthesizerService_.sendRawMidi(ev.data);
          }
        }
        isMidiPlaying = false;
        runOnUiThread(new Runnable() {
          @Override
          public void run() {
            Toast.makeText(PianoActivity2.this, "MIDI再生終了", Toast.LENGTH_SHORT).show();
          }
        });
      }
    });
    midiPlayThread.start();
  }

  @Override
  protected void onDestroy() {
    stopMidiPlayback();
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.HONEYCOMB_MR1) {
      unregisterReceiver(usbReceiver_);
    }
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
    SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
    prefs.unregisterOnSharedPreferenceChangeListener(this);
  }

  public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
    if (key.equals("keyboard_type")) {
      String keyboardType = prefs.getString(key, "2row");
      keyboard_.setKeyboardSpec(KeyboardSpec.make(keyboardType));
    } else if (key.equals("vel_sens") || key.equals("vel_avg")) {
      float velSens = prefs.getFloat("vel_sens", 0.5f);
      float velAvg = prefs.getFloat("vel_avg", 64);
      keyboard_.setVelocitySensitivity(velSens, velAvg);
    } else if (key.equals("midi_channel")) {
      currentChannel = Integer.parseInt(prefs.getString(key, "0"));
      if (synthesizerService_ != null) {
        synthesizerService_.setCurrentChannel(currentChannel);
      }
    }
  }

  @Override
  protected void onNewIntent(Intent intent) {
    connectUsbFromIntent(intent);
  }

  boolean connectUsbMidi(UsbDevice device) {
    if (synthesizerService_ != null) {
      return synthesizerService_.connectUsbMidi(device);
    }
    usbDevicePending_ = device;
    return true;
  }

  @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
  boolean connectUsbFromIntent(Intent intent) {
    if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
      UsbDevice device = (UsbDevice)intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
      return connectUsbMidi(device);
    } else {
      return false;
    }
  }

  @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
  void setupUsbMidi(Intent intent) {
    permissionIntent_ = PendingIntent.getBroadcast(this, 0, new Intent(
            ACTION_USB_PERMISSION), PendingIntent.FLAG_IMMUTABLE);
    IntentFilter filter = new IntentFilter();
    filter.addAction(ACTION_USB_PERMISSION);
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      registerReceiver(usbReceiver_, filter, RECEIVER_EXPORTED);
    } else {
      registerReceiver(usbReceiver_, filter);
    }
    connectUsbFromIntent(intent);
  }

  private static final String ACTION_USB_PERMISSION = "com.levien.synthesizer.USB_PERSMISSION";
  BroadcastReceiver usbReceiver_ = new BroadcastReceiver() {
    @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
    public void onReceive(Context context, Intent intent) {
      String action = intent.getAction();
      if (ACTION_USB_PERMISSION.equals(action)) {
        synchronized (this) {
          UsbDevice device = (UsbDevice)intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
          if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
            connectUsbMidi(device);
          }
          permissionRequestPending_ = false;
        }
      }
    }
  };

  public void sendMidiBytes(byte[] buf) {
    if (synthesizerService_ != null) {
      synthesizerService_.sendRawMidi(buf);
    }
  }

  @TargetApi(Build.VERSION_CODES.HONEYCOMB_MR1)
  protected void onSynthConnected() {
    final MidiListener synthMidi = synthesizerService_.getMidiListener();
    keyboard_.setMidiListener(synthMidi);

    cutoffKnob_.setKnobListener(new KnobListener() {
      public void onKnobChanged(double newValue) {
        int value = (int)Math.round(newValue * 127);
        synthMidi.onController(0, 1, value);
      }
    });
    resonanceKnob_.setKnobListener(new KnobListener() {
      public void onKnobChanged(double newValue) {
        int value = (int)Math.round(newValue * 127);
        synthMidi.onController(0, 2, value);
      }
    });
    overdriveKnob_.setKnobListener(new KnobListener() {
      public void onKnobChanged(double newValue) {
        int value = (int)Math.round(newValue * 127);
        synthMidi.onController(0, 3, value);
      }
    });

    synthesizerService_.setMidiListener(new MidiAdapter() {
      public void onNoteOn(final int channel, final int note, final int velocity) {
        runOnUiThread(new Runnable() {
          public void run() {
            keyboard_.onNote(note, velocity);
          }
        });
      }

      public void onNoteOff(final int channel, final int note, final int velocity) {
        runOnUiThread(new Runnable() {
          public void run() {
            keyboard_.onNote(note, 0);
          }
        });
      }

      public void onController(final int channel, final int cc, final int value) {
        runOnUiThread(new Runnable() {
          public void run() {
            if (cc == PITCH_DIAL) {
              cutoffKnob_.setValue(value * (1.0 / 127));
              synthMidi.onController(0, 1, value);
            } else if (cc == RESONANCE_DIAL) {
              resonanceKnob_.setValue(value * (1.0 / 127));
              synthMidi.onController(0, 2, value);
            } else if (cc == EDIT_DIAL) {
              overdriveKnob_.setValue(value * (1.0 / 127));
              synthMidi.onController(0, 3, value);
            } else if (cc == 98) {
              currentDial = value;
            } else if (cc == 97) {
              switch (currentDial) {
                case VALUE_ENCODER:
                  int currentPos = presetSpinner_.getSelectedItemPosition();
                  presetSpinner_.setSelection(currentPos - 1);
                  break;
              }
            } else if (cc == 96) {
              switch (currentDial) {
                case VALUE_ENCODER:
                  int currentPos = presetSpinner_.getSelectedItemPosition();
                  presetSpinner_.setSelection(currentPos + 1);
                  break;
              }
            }
          }
        });
      }

      @Override
      public void onProgramChange(final int channel, final int program) {
        runOnUiThread(new Runnable() {
          public void run() {
            if (program < 32) {
              presetSpinner_.setSelection(program);
            }
          }
        });
      }
    });

    if (presetSpinner_.getAdapter() == null) {
      loadPatchNameListUI();
    }

    presetSpinner_.setOnItemSelectedListener(new OnItemSelectedListener() {
      public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
        synthesizerService_.getMidiListener().onProgramChange(0, position);
      }
      public void onNothingSelected(AdapterView<?> parent) {
      }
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
            UsbManager usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
            usbManager.requestPermission(device, permissionIntent_);
          }
        }
      }
    }
  }

  private void loadPatchNameListUI() {
    List<String> patchNames = synthesizerService_.getPatchNames();
    ArrayAdapter<String> adapter = new ArrayAdapter<String>(
            PianoActivity2.this, android.R.layout.simple_spinner_item, patchNames);
    adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
    presetSpinner_.setAdapter(adapter);
  }

  protected void onSynthDisconnected() {
    synthesizerService_.setMidiListener(null);
  }

  private KeyboardView keyboard_;
  private KnobView cutoffKnob_;
  private KnobView resonanceKnob_;
  private KnobView overdriveKnob_;
  private Spinner presetSpinner_;
  private PendingIntent permissionIntent_;
  private boolean permissionRequestPending_;
  private UsbDevice usbDevicePending_;
}


