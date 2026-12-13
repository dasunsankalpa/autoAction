import React, { useEffect, useRef, useState } from "react";
import { requireOptionalNativeModule } from "expo";
import {
  Alert, Animated, AppState, Linking, Modal, PanResponder, Pressable,
  ScrollView, StatusBar, StyleSheet, Text, TextInput, View,
} from "react-native";

const recorder = requireOptionalNativeModule("ActionRecorder");
const initial = { connected: false, mode: "idle", message: "Enable the Android accessibility service to begin.", count: 0 };

function Btn({ label, onPress, disabled = false, secondary = false, danger = false }) {
  return (
    <Pressable accessibilityRole="button" accessibilityState={{ disabled }}
      disabled={disabled} onPress={onPress}
      style={[styles.button, secondary && styles.secondary, danger && styles.danger, disabled && styles.disabled]}>
      <Text style={[styles.buttonText, secondary && styles.secondaryText, danger && styles.dangerText, disabled && styles.disabledText]}>
        {label}
      </Text>
    </Pressable>
  );
}

function formatDuration(ms) {
  const s = Math.floor(ms / 1000);
  const m = Math.floor(s / 60);
  return `${String(m).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`;
}

function MacroEditor({ macro, busy, connected, error, onClose, onSave }) {
  const [steps, setSteps] = useState(() => macro.steps.map((step, index) => ({
    ...step, index, key: `step-${index}`,
  })));
  const [seconds, setSeconds] = useState("2");
  const nextWait = useRef(0);
  const waitMs = Number(seconds) * 1000;
  const validWait = /^\d+(\.\d{1,3})?$/.test(seconds) &&
    waitMs >= 1 && waitMs <= 2147483647;
  const order = steps.map(step => step.index === undefined ? { waitMs: step.waitMs } : { index: step.index });

  function moveStep(index, distance) {
    setSteps(current => {
      const reordered = [...current];
      const [step] = reordered.splice(index, 1);
      reordered.splice(index + distance, 0, step);
      return reordered;
    });
  }

  function addWait() {
    const key = `wait-${nextWait.current++}`;
    setSteps(current => [...current, { key, action: "wait", waitMs: Math.round(waitMs) }]);
  }

  return (
    <Modal visible animationType="fade" transparent onRequestClose={() => { if (!busy) onClose(); }}>
      <View style={styles.scrim}>
        <View style={[styles.card, styles.renameCard, styles.macroEditor]}>
          <Text style={styles.cardTitle}>Edit {macro.name}</Text>
          <ScrollView keyboardShouldPersistTaps="handled" style={styles.macroEditorScroll}
            contentContainerStyle={styles.macroSteps}>
            {steps.map((step, index) => (
              <View style={styles.macroStep} key={step.key}>
                <Text style={styles.copy}>
                  {index + 1}. {step.action === "wait" ? `Wait ${step.waitMs / 1000}s` :
                    ({ click: "Click", back: "Back", manual_scroll: "Scroll" }[step.action] ?? step.action)}
                </Text>
                <View style={styles.row}>
                  <Btn label="Move up" secondary disabled={busy || index === 0} onPress={() => moveStep(index, -1)} />
                  <Btn label="Move down" secondary disabled={busy || index === steps.length - 1}
                    onPress={() => moveStep(index, 1)} />
                  <Btn label="Remove" secondary disabled={busy}
                    onPress={() => setSteps(current => current.filter(item => item.key !== step.key))} />
                </View>
              </View>
            ))}
            <Text style={styles.copy}>Wait duration in seconds</Text>
            <TextInput accessibilityLabel="Wait duration in seconds" value={seconds} onChangeText={setSeconds}
              editable={!busy} keyboardType="decimal-pad" style={styles.input} />
            <Btn label="Add Wait" secondary disabled={busy || !validWait} onPress={addWait} />
          </ScrollView>
          {!!error && <Text style={styles.copy}>{error}</Text>}
          <View style={styles.row}>
            <Btn label="Save Changes" disabled={busy || !steps.length} onPress={() => onSave(order, false)} />
            <Btn label="Save & Record More" secondary disabled={busy || !connected || !steps.length}
              onPress={() => onSave(order, true)} />
            <Btn label="Cancel" secondary disabled={busy} onPress={onClose} />
          </View>
        </View>
      </View>
    </Modal>
  );
}

export default function App() {
  const [state, setState] = useState(initial);
  const [recordings, setRecordings] = useState([]);
  const [macros, setMacros] = useState([]);
  const [rename, setRename] = useState(null);
  const [macroNameDialog, setMacroNameDialog] = useState(null);
  const [editingMacro, setEditingMacro] = useState(null);
  const [title, setTitle] = useState("");
  const [accountCount, setAccountCount] = useState(null);
  const [accountCountDraft, setAccountCountDraft] = useState(null);
  const [loadingAccountCount, setLoadingAccountCount] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [showPanel, setShowPanel] = useState(false);
  const [onboarded, setOnboarded] = useState(false);

  const operation = useRef(false);
  const lastMode = useRef("idle");
  const panPos = useRef(new Animated.ValueXY({ x: 0, y: 0 })).current;
  const panResponder = useRef(PanResponder.create({
    onStartShouldSetPanResponder: () => true,
    onPanResponderMove: Animated.event([null, { dx: panPos.x, dy: panPos.y }], { useNativeDriver: false }),
    onPanResponderRelease: () => panPos.extractOffset(),
  })).current;

  const idle = state.mode === "idle";
  const recording = state.mode === "recording";
  const paused = state.mode === "paused";
  const unsaved = state.mode === "unsaved";
  const replaying = state.mode === "replaying";
  const active = recording || paused || replaying || unsaved;
  const countToSave = Number(accountCountDraft);
  const validAccountCount = /^\d+$/.test(accountCountDraft ?? "") &&
    countToSave >= 1 && countToSave <= 2147483647;

  useEffect(() => {
    if (active) setShowPanel(true);
    if (idle && lastMode.current !== "idle") setShowPanel(false);
  }, [active, idle]);

  async function refreshList() {
    if (!recorder) return;
    const [list, macroList] = await Promise.all([recorder.recordings(), recorder.macros()]);
    setRecordings(list);
    setMacros(macroList);
  }

  useEffect(() => {
    if (!recorder) return;
    let subscribed = true;
    let pending = false;
    async function refresh() {
      if (pending || AppState.currentState === "background") return;
      pending = true;
      try {
        const status = await recorder.state();
        if (!subscribed) return;
        setState(status);
        if (lastMode.current !== status.mode) {
          lastMode.current = status.mode;
          if (status.mode === "idle" || status.mode === "unsaved") await refreshList();
        }
      } catch (f) {
        if (subscribed) setError(f.message);
      } finally { pending = false; }
    }
    refreshList().catch(f => { if (subscribed) setError(f.message); });
    recorder.getAccountCount()
      .then(count => { if (subscribed) setAccountCount(count); })
      .catch(f => { if (subscribed) setError(f.message); })
      .finally(() => { if (subscribed) setLoadingAccountCount(false); });
    void refresh();
    const timer = setInterval(refresh, 450);
    const appState = AppState.addEventListener("change", m => {
      if (m === "active") { void refresh(); refreshList().catch(() => {}); }
    });
    return () => { subscribed = false; clearInterval(timer); appState.remove(); };
  }, []);

  async function run(action) {
    if (!recorder || operation.current) return;
    operation.current = true;
    setBusy(true);
    setError("");
    try {
      await action();
      const status = await recorder.state();
      setState(status);
      if (status.mode === "idle") await refreshList();
    } catch (f) {
      setError(f.message);
    } finally {
      operation.current = false;
      setBusy(false);
    }
  }

  function remove(item) {
    Alert.alert("Delete recording", `Permanently delete "${item.name}"?`, [
      { text: "Cancel", style: "cancel" },
      { text: "Delete", style: "destructive", onPress: () => run(() => recorder.delete(item.id)) },
    ]);
  }

  function openMacroNameDialog(macro = {}) {
    setError("");
    setTitle(macro.name ?? "");
    setMacroNameDialog(macro);
  }

  function closeNameDialog() {
    setRename(null);
    setMacroNameDialog(null);
  }

  function saveName() {
    run(async () => {
      if (rename) await recorder.rename(rename.id, title);
      else if (macroNameDialog?.id) await recorder.renameMacro(macroNameDialog.id, title);
      else {
        await recorder.startMacroRecording(title);
        resetRecordingPanel();
      }
      closeNameDialog();
    });
  }

  function saveMacroChanges(order, recordMore) {
    run(async () => {
      await recorder.editMacro(editingMacro.id, order);
      setEditingMacro(null);
      if (recordMore) {
        await recorder.recordMoreMacroSteps(editingMacro.id);
        resetRecordingPanel();
      }
    });
  }

  function deleteMacro(macro) {
    Alert.alert("Delete macro", `Permanently delete "${macro.name}"?`, [
      { text: "Cancel", style: "cancel" },
      { text: "Delete", style: "destructive", onPress: () => run(() => recorder.deleteMacro(macro.id)) },
    ]);
  }

  function resetRecordingPanel() {
    panPos.setValue({ x: 0, y: 0 });
    panPos.setOffset({ x: 0, y: 0 });
    setShowPanel(true);
  }

  async function handleStartRecording() {
    if (!state.connected) {
      Alert.alert("Accessibility service required",
        "Enable Bing Recorder in Accessibility Settings first.", [
          { text: "Open Settings", onPress: () => run(recorder.openSettings) },
          { text: "Cancel", style: "cancel" },
        ]);
      return;
    }
    resetRecordingPanel();
    run(() => recorder.startRecording());
  }

  async function handleReplay(item, continuous = false) {
    if (!state.connected) {
      Alert.alert("Accessibility service required",
        "Enable Bing Recorder in Accessibility Settings first.", [
          { text: "Open Settings", onPress: () => run(recorder.openSettings) },
          { text: "Cancel", style: "cancel" },
        ]);
      return;
    }
    run(() => continuous ? recorder.continuousReplay(item.id) : recorder.replay(item.id));
  }

  function editAccountCount() {
    setError("");
    if (accountCount !== null) {
      setAccountCountDraft(String(accountCount));
      return;
    }
    run(async () => {
      const count = await recorder.getAccountCount();
      setAccountCount(count);
      setAccountCountDraft(String(count));
    });
  }

  function saveAccountCount() {
    if (!validAccountCount) return;
    run(async () => {
      await recorder.setAccountCount(countToSave);
      setAccountCount(countToSave);
      setAccountCountDraft(null);
    });
  }

  function handleStop() { run(() => recorder.stop()); }
  function handleCancel() {
    Alert.alert("Cancel recording", "Discard all captured actions?", [
      { text: "Keep recording", style: "cancel" },
      { text: "Discard", style: "destructive", onPress: () => run(() => recorder.cancel()) },
    ]);
  }

  if (recorder && !state.connected && !onboarded) {
    return (
      <View style={styles.screen}>
        <StatusBar barStyle="light-content" backgroundColor="#132723" />
        <View style={styles.onboard}>
          <Text style={styles.heading}>Setup required</Text>
          <Text style={styles.onboardBody}>
            Bing Recorder uses Android's Accessibility Service to record and replay gestures inside Microsoft Bing.
            Enable it once in Settings before using the app.
          </Text>
          <View style={styles.onboardSteps}>
            <Text style={styles.onboardStep}>1.  Tap <Text style={styles.bold}>Open Accessibility Settings</Text> below.</Text>
            <Text style={styles.onboardStep}>2.  Find <Text style={styles.bold}>Bing Recorder</Text> in the list.</Text>
            <Text style={styles.onboardStep}>3.  Toggle it <Text style={styles.bold}>ON</Text> and confirm.</Text>
            <Text style={styles.onboardStep}>4.  Return here — the app will be ready.</Text>
          </View>
          <Btn label="Open Accessibility Settings"
            onPress={() => recorder ? run(recorder.openSettings) : Linking.sendIntent("android.settings.ACCESSIBILITY_SETTINGS")} />
          <Btn label="I already enabled it" secondary onPress={() => setOnboarded(true)} />
        </View>
      </View>
    );
  }

  return (
    <View style={styles.screen}>
      <StatusBar barStyle="light-content" backgroundColor="#132723" />
      <ScrollView contentContainerStyle={styles.content} keyboardShouldPersistTaps="handled">

        <Text style={styles.heading}>Bing Recorder</Text>
        <Text style={styles.subheading}>Records and replays gestures inside Microsoft Bing.</Text>

        {!recorder ? (
          <View style={styles.card}>
            <Text style={styles.cardTitle}>Native build required</Text>
            <Text style={styles.copy}>Open an Android build containing the Action Recorder module.</Text>
          </View>
        ) : (
          <>
            {(error || !state.connected) && (
              <View style={styles.banner}>
                <Text style={styles.bannerText}>{error || state.message}</Text>
                {!state.connected && (
                  <Btn label="Accessibility settings" onPress={() => run(recorder.openSettings)} disabled={busy} />
                )}
              </View>
            )}

            <View style={styles.card}>
              <Text style={styles.cardTitle}>
                {recording ? (state.recordingMacro ? `Recording macro ${state.recordingMacro}…` : "Recording in Bing…")
                  : paused ? "Paused" : replaying ? "Replaying in Bing…" : "Ready"}
              </Text>
              <Text style={styles.copy}>
                {state.message}
              </Text>
              <Btn
                label={active ? "Session active — use overlay controls" : "Start Manual Recording"}
                disabled={busy || !idle || !state.connected}
                onPress={handleStartRecording}
              />
            </View>

            <Btn label={accountCount === null ? "Account Count" : `Account Count: ${accountCount}`}
              secondary disabled={busy || !idle || loadingAccountCount} onPress={editAccountCount} />

            <Text style={styles.section}>Saved recordings</Text>
            {recordings.length === 0 ? (
              <Text style={styles.subheading}>No recordings yet.</Text>
            ) : recordings.map(item => (
              <View style={styles.card} key={item.id}>
                <Text style={styles.cardTitle}>{item.name}</Text>
                <Text style={styles.copy}>{item.count} {item.count === 1 ? "action" : "actions"}</Text>
                <View style={styles.row}>
                  <Btn label="Replay" disabled={!state.connected || !idle || busy}
                    onPress={() => handleReplay(item)} />
                  <Btn label="Rename" secondary disabled={!idle || busy}
                    onPress={() => { setRename(item); setTitle(item.name); }} />
                  <Btn label="Delete" danger disabled={busy || (!idle && !unsaved)}
                    onPress={() => remove(item)} />
                </View>
                <Btn label="Continuous Replay" secondary disabled={!state.connected || !idle || busy}
                  onPress={() => handleReplay(item, true)} />
              </View>
            ))}

            <Text style={styles.section}>Macros</Text>
            <Btn label="Create Macro" onPress={() => openMacroNameDialog()}
              disabled={!state.connected || !idle || busy || macros.length >= recorder.maxMacros} />
            {macros.length >= recorder.maxMacros && (
              <Text style={styles.subheading}>You can save up to {recorder.maxMacros} macros.</Text>
            )}
            {macros.length === 0 && <Text style={styles.subheading}>No macros saved.</Text>}
            {macros.map(macro => (
              <View style={styles.card} key={macro.id}>
                <Text style={styles.cardTitle}>{macro.name}</Text>
                <Text style={styles.copy}>{macro.steps.length} {macro.steps.length === 1 ? "step" : "steps"}</Text>
                <View style={styles.row}>
                  <Btn label="Edit" disabled={!idle || busy}
                    onPress={() => { setError(""); setEditingMacro(macro); }} />
                  <Btn label="Rename" secondary disabled={!idle || busy} onPress={() => openMacroNameDialog(macro)} />
                  <Btn label="Delete" danger disabled={!idle || busy} onPress={() => deleteMacro(macro)} />
                </View>
              </View>
            ))}
          </>
        )}
      </ScrollView>

      {showPanel && (
        <Animated.View style={[styles.panel, { transform: panPos.getTranslateTransform() }]}>
          <View style={styles.panelHandle} {...panResponder.panHandlers}>
            <Text style={styles.panelTitle}>
              {recording ? "● REC" : paused ? "⏸ PAUSED" : replaying ? "▶ REPLAY" : "■ DONE"}
            </Text>
            <Text style={styles.panelDuration}>{formatDuration(state.elapsedMs ?? 0)}</Text>
          </View>
          <Text style={styles.panelCount}>{state.count} {state.count === 1 ? "action" : "actions"}</Text>
          <Text style={styles.panelStatus} numberOfLines={2}>{state.message}</Text>
          <View style={styles.panelRow}>
            {(recording || paused) && (
              <Pressable style={[styles.panelBtn, styles.panelBtnPrimary]}
                disabled={busy} onPress={() => run(recorder.pause)}>
                <Text style={styles.panelBtnText}>{paused ? "Resume" : "Pause"}</Text>
              </Pressable>
            )}
            {replaying && (
              <Pressable style={[styles.panelBtn, styles.panelBtnPrimary]}
                disabled={busy} onPress={() => run(recorder.pause)}>
                <Text style={styles.panelBtnText}>Pause</Text>
              </Pressable>
            )}
            {(recording || paused || unsaved) && (
              <Pressable style={[styles.panelBtn, styles.panelBtnStop]}
                disabled={busy} onPress={handleStop}>
                <Text style={styles.panelBtnText}>Stop</Text>
              </Pressable>
            )}
            {replaying && (
              <Pressable style={[styles.panelBtn, styles.panelBtnStop]}
                disabled={busy} onPress={handleStop}>
                <Text style={styles.panelBtnText}>Stop</Text>
              </Pressable>
            )}
            {(recording || paused) && (
              <Pressable style={[styles.panelBtn, styles.panelBtnCancel]}
                disabled={busy} onPress={handleCancel}>
                <Text style={styles.panelBtnText}>Cancel</Text>
              </Pressable>
            )}
            {!active && (
              <Pressable style={[styles.panelBtn, styles.panelBtnClose]}
                onPress={() => setShowPanel(false)}>
                <Text style={styles.panelBtnText}>Close</Text>
              </Pressable>
            )}
          </View>
        </Animated.View>
      )}

      <Modal visible={accountCountDraft !== null} animationType="fade" transparent
        onRequestClose={() => { if (!busy) setAccountCountDraft(null); }}>
        <View style={styles.scrim}>
          <View style={[styles.card, styles.renameCard]}>
            <Text style={styles.cardTitle}>Account Count</Text>
            <TextInput accessibilityLabel="Account Count" value={accountCountDraft ?? ""}
              onChangeText={setAccountCountDraft} keyboardType="number-pad"
              editable={!busy} style={styles.input} maxLength={10} />
            {(error || !validAccountCount) && (
              <Text style={styles.copy}>{error || "Enter a positive whole number."}</Text>
            )}
            <View style={styles.row}>
              <Btn label="Save" disabled={!validAccountCount || busy} onPress={saveAccountCount} />
              <Btn label="Cancel" secondary disabled={busy} onPress={() => setAccountCountDraft(null)} />
            </View>
          </View>
        </View>
      </Modal>

      {editingMacro && (
        <MacroEditor macro={editingMacro} busy={busy} connected={state.connected} error={error}
          onClose={() => { setError(""); setEditingMacro(null); }} onSave={saveMacroChanges} />
      )}

      <Modal visible={!!(rename || macroNameDialog)} animationType="fade" transparent
        onRequestClose={() => { if (!busy) closeNameDialog(); }}>
        <View style={styles.scrim}>
          <View style={[styles.card, styles.renameCard]}>
            <Text style={styles.cardTitle}>
              {rename ? "Rename recording" : macroNameDialog?.id ? "Rename macro" : "Create Macro"}
            </Text>
            <TextInput accessibilityLabel={rename ? "Recording name" : "Macro name"} value={title} onChangeText={setTitle}
              editable={!busy} style={styles.input} maxLength={80} />
            {!!macroNameDialog && !macroNameDialog.id && (
              <Text style={styles.copy}>Open Bing after starting, then use the recorder overlay to capture the macro.</Text>
            )}
            {!!error && <Text style={styles.copy}>{error}</Text>}
            <View style={styles.row}>
              <Btn label={rename || macroNameDialog?.id ? "Save" : "Start Macro Recording"}
                disabled={!title.trim() || busy} onPress={saveName} />
              <Btn label="Cancel" secondary disabled={busy} onPress={closeNameDialog} />
            </View>
          </View>
        </View>
      </Modal>
    </View>
  );
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: "#132723", paddingTop: StatusBar.currentHeight ?? 0 },
  onboard: { flex: 1, padding: 28, paddingTop: 60, gap: 20, justifyContent: "center" },
  onboardBody: { color: "#c9dcd3", fontSize: 15, lineHeight: 23 },
  onboardSteps: { backgroundColor: "#1e3d30", borderRadius: 14, padding: 16, gap: 10 },
  onboardStep: { color: "#c9dcd3", fontSize: 14, lineHeight: 22 },
  bold: { color: "#f5faf5", fontWeight: "700" },
  content: { padding: 20, paddingBottom: 120, gap: 13 },
  heading: { color: "#f5faf5", fontSize: 34, fontWeight: "800" },
  subheading: { color: "#c9dcd3", fontSize: 15, lineHeight: 22 },
  card: { backgroundColor: "#f5f8f2", borderRadius: 16, padding: 16, gap: 10 },
  cardTitle: { color: "#152e26", fontSize: 19, fontWeight: "700" },
  section: { color: "#f5faf5", fontSize: 22, fontWeight: "700", marginTop: 8 },
  copy: { color: "#405b50", fontSize: 14, lineHeight: 20 },
  row: { flexDirection: "row", flexWrap: "wrap", gap: 8 },
  button: { backgroundColor: "#195847", borderRadius: 10, paddingHorizontal: 14, paddingVertical: 11, alignSelf: "flex-start" },
  secondary: { backgroundColor: "#dbeae1" },
  danger: { backgroundColor: "#7a1c1c" },
  disabled: { backgroundColor: "#e1e6df" },
  buttonText: { color: "#fff", fontWeight: "700" },
  secondaryText: { color: "#194b3d" },
  dangerText: { color: "#fff" },
  disabledText: { color: "#526057" },
  banner: { backgroundColor: "#1e3d30", borderRadius: 12, padding: 14, gap: 10 },
  bannerText: { color: "#c9dcd3", fontSize: 14, lineHeight: 20 },
  panel: {
    position: "absolute", bottom: 40, left: 16, right: 16,
    backgroundColor: "#0f2820", borderRadius: 18, padding: 16, gap: 8,
    shadowColor: "#000", shadowOffset: { width: 0, height: 4 },
    shadowOpacity: 0.5, shadowRadius: 12, elevation: 16,
  },
  panelHandle: { flexDirection: "row", justifyContent: "space-between", alignItems: "center" },
  panelTitle: { color: "#e05555", fontWeight: "800", fontSize: 14 },
  panelDuration: { color: "#f5faf5", fontWeight: "700", fontSize: 20, fontVariant: ["tabular-nums"] },
  panelCount: { color: "#90ae9e", fontSize: 13 },
  panelStatus: { color: "#c9dcd3", fontSize: 12, lineHeight: 17 },
  panelRow: { flexDirection: "row", gap: 8, marginTop: 4 },
  panelBtn: { flex: 1, borderRadius: 10, paddingVertical: 11, alignItems: "center" },
  panelBtnPrimary: { backgroundColor: "#195847" },
  panelBtnStop: { backgroundColor: "#7a3010" },
  panelBtnCancel: { backgroundColor: "#5a1a1a" },
  panelBtnClose: { backgroundColor: "#2a3d35" },
  panelBtnText: { color: "#fff", fontWeight: "700", fontSize: 13 },
  scrim: { flex: 1, backgroundColor: "#0008", justifyContent: "center", padding: 24 },
  renameCard: { gap: 16 },
  macroEditor: { maxHeight: "85%", flexShrink: 1 },
  macroEditorScroll: { flexShrink: 1 },
  macroSteps: { gap: 12 },
  macroStep: { gap: 6 },
  input: { borderColor: "#90ae9e", borderWidth: 1, borderRadius: 8, color: "#132723", padding: 12 },
});
