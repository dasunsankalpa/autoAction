import React, { useEffect, useRef, useState } from "react";
import { requireOptionalNativeModule } from "expo";
import {
  Alert, Animated, AppState, Linking, Modal, PanResponder, Pressable,
  ScrollView, StatusBar, StyleSheet, Text, TextInput, View,
} from "react-native";

const recorder = requireOptionalNativeModule("ActionRecorder");
const initial = { connected: false, mode: "idle", message: "Enable the Android accessibility service to begin.", count: 0 };

function Button({ label, onPress, disabled = false, secondary = false, danger = false }) {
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

export default function App() {
  const [state, setState] = useState(initial);
  const [apps, setApps] = useState([]);
  const [target, setTarget] = useState(null);
  const [approved, setApproved] = useState(0);
  const [recordings, setRecordings] = useState([]);
  const [chooser, setChooser] = useState(false);
  const [rename, setRename] = useState(null);
  const [title, setTitle] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [showSettings, setShowSettings] = useState(false);
  const [showPanel, setShowPanel] = useState(false);
  const [onboarded, setOnboarded] = useState(false);
  const [recordStart, setRecordStart] = useState(null);
  const [elapsed, setElapsed] = useState(0);

  const operation = useRef(false);
  const lastMode = useRef("idle");
  const currentTarget = useRef(null);
  const panPos = useRef(new Animated.ValueXY({ x: 0, y: 0 })).current;

  const panResponder = useRef(PanResponder.create({
    onStartShouldSetPanResponder: () => true,
    onPanResponderMove: Animated.event([null, { dx: panPos.x, dy: panPos.y }], { useNativeDriver: false }),
    onPanResponderRelease: () => panPos.extractOffset(),
  })).current;

  const idle = state.mode === "idle";
  const recording = state.mode === "recording" || state.mode === "arming_record";
  const paused = state.mode === "paused";
  const unsaved = state.mode === "unsaved";
  const playing = state.mode === "replaying" || paused;

  // Duration timer
  useEffect(() => {
    if (recording) {
      if (!recordStart) setRecordStart(Date.now());
      const t = setInterval(() => setElapsed(Date.now() - (recordStart ?? Date.now())), 500);
      return () => clearInterval(t);
    } else {
      setRecordStart(null);
      setElapsed(0);
    }
  }, [recording, recordStart]);

  async function refreshList() {
    const packageName = currentTarget.current;
    const [list, count] = await Promise.all([
      recorder.recordings(),
      packageName ? recorder.approvalCount(packageName) : 0,
    ]);
    setRecordings(list);
    if (packageName === currentTarget.current) setApproved(count);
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
          if (status.mode === "idle" || status.mode === "unsaved") {
            await refreshList();
            if (status.mode === "idle") setShowPanel(false);
          }
        }
      } catch (f) {
        if (subscribed) setError(f.message);
      } finally {
        pending = false;
      }
    }
    refreshList().catch(f => { if (subscribed) setError(f.message); });
    void refresh();
    const timer = setInterval(refresh, 450);
    const appState = AppState.addEventListener("change", mode => {
      if (mode === "active") {
        void refresh();
        refreshList().catch(f => { if (subscribed) setError(f.message); });
      }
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

  function choose(app) {
    currentTarget.current = app.id;
    setTarget(app);
    setApproved(0);
    setChooser(false);
    void run(refreshList);
  }

  function approve() {
    if (!target) return;
    Alert.alert(
      "Approve test screens",
      "Only approve screens containing test data. Skip login, payment, account, and custom PIN screens.",
      [
        { text: "Cancel", style: "cancel" },
        { text: "Continue", onPress: () => run(() => recorder.approveScreens(target.id)) },
      ]
    );
  }

  function remove(item) {
    Alert.alert("Delete recording", `Permanently delete "${item.name}"?`, [
      { text: "Cancel", style: "cancel" },
      { text: "Delete", style: "destructive", onPress: () => run(() => recorder.delete(item.id)) },
    ]);
  }

  function handleStartRecording() {
    if (!target || !approved) {
      Alert.alert(
        "Setup required",
        "Choose a test app and approve at least one screen in Settings before recording.",
        [
          { text: "Open Settings", onPress: () => setShowSettings(true) },
          { text: "Cancel", style: "cancel" },
        ]
      );
      return;
    }
    panPos.setValue({ x: 0, y: 0 });
    panPos.setOffset({ x: 0, y: 0 });
    setShowPanel(true);
    run(() => recorder.startRecording(target.id));
  }

  function handleStop() {
    run(async () => {
      await recorder.stop();
      setShowPanel(false);
    });
  }

  function handleClose() {
    if (recording || paused) {
      Alert.alert("Close panel", "Recording is in progress. Stop and save first, or discard?", [
        { text: "Keep recording", style: "cancel" },
        { text: "Stop and save", onPress: handleStop },
        { text: "Discard", style: "destructive", onPress: () => { run(recorder.stop); setShowPanel(false); } },
      ]);
    } else {
      setShowPanel(false);
    }
  }

  const canRecord = !!recorder && !!state.connected && !!approved && !!target;

  // Show onboarding until accessibility service is connected
  if (recorder && !state.connected && !onboarded) {
    return (
      <View style={styles.screen}>
        <StatusBar barStyle="light-content" backgroundColor="#132723" />
        <View style={styles.onboard}>
          <Text style={styles.heading}>Setup required</Text>
          <Text style={styles.onboardBody}>
            Action Recorder uses Android's Accessibility Service to record and replay actions.
            You must enable it once in Settings before using the app.
          </Text>
          <View style={styles.onboardSteps}>
            <Text style={styles.onboardStep}>1.  Tap <Text style={styles.bold}>Open Accessibility Settings</Text> below.</Text>
            <Text style={styles.onboardStep}>2.  Find <Text style={styles.bold}>Action Recorder</Text> in the list.</Text>
            <Text style={styles.onboardStep}>3.  Toggle it <Text style={styles.bold}>ON</Text> and confirm.</Text>
            <Text style={styles.onboardStep}>4.  Return here — the app will be ready.</Text>
          </View>
          <Button label="Open Accessibility Settings"
            onPress={() => {
              if (recorder) run(recorder.openSettings);
              else Linking.sendIntent('android.settings.ACCESSIBILITY_SETTINGS');
            }} />
          <Button label="I already enabled it" secondary onPress={() => setOnboarded(true)} />
        </View>
      </View>
    );
  }

  return (
    <View style={styles.screen}>
      <StatusBar barStyle="light-content" backgroundColor="#132723" />
      <ScrollView contentContainerStyle={styles.content} keyboardShouldPersistTaps="handled">

        <Text style={styles.heading}>Mine</Text>
        <Text style={styles.subheading}>Record and replay supported actions in approved Android test screens.</Text>

        {!recorder ? (
          <View style={styles.card}>
            <Text style={styles.cardTitle}>Native build required</Text>
            <Text style={styles.copy}>Open an Android build containing the Action Recorder module to record and replay.</Text>
          </View>
        ) : (
          <>
            {/* Status banner */}
            {(error || !state.connected) && (
              <View style={styles.banner}>
                <Text style={styles.bannerText}>{error || state.message}</Text>
                {!state.connected && (
                  <Button label="Accessibility settings" onPress={() => run(recorder.openSettings)} disabled={busy} />
                )}
              </View>
            )}

            {/* Start Recording */}
            <View style={styles.card}>
              <Text style={styles.cardTitle}>
                {target ? `${target.label}` : "No test app selected"}
              </Text>
              {target && (
                <Text style={styles.copy}>
                  {approved} approved {approved === 1 ? "screen" : "screens"}
                </Text>
              )}
              <Button
                label="Start Recording"
                disabled={busy || !idle || playing || recording}
                onPress={handleStartRecording}
              />
              {!canRecord && idle && (
                <Text style={styles.hint}>
                  {!state.connected
                    ? "Enable the accessibility service first."
                    : !target
                    ? "Choose a test app in Settings."
                    : "Approve at least one screen in Settings."}
                </Text>
              )}
            </View>

            {/* Settings section */}
            <Pressable style={styles.sectionRow} onPress={() => setShowSettings(v => !v)}>
              <Text style={styles.section}>Settings</Text>
              <Text style={styles.chevron}>{showSettings ? "▲" : "▼"}</Text>
            </Pressable>

            {showSettings && (
              <View style={styles.card}>
                <Text style={styles.cardTitle}>Test app</Text>
                <Text style={styles.copy}>{target ? `${target.label} · ${target.id}` : "No app selected"}</Text>
                <View style={styles.row}>
                  <Button label="Choose test app" secondary disabled={!idle || busy}
                    onPress={() => run(async () => { setApps(await recorder.apps()); setChooser(true); })} />
                  <Button label="Approve screens" secondary disabled={!target || !state.connected || !idle || busy}
                    onPress={approve} />
                </View>
                {!!approved && (
                  <Button label="Forget approved screens" secondary disabled={!idle || busy}
                    onPress={() => Alert.alert(
                      "Forget approved screens",
                      "This app will need fresh screen approval before recording or replay.",
                      [
                        { text: "Cancel", style: "cancel" },
                        { text: "Forget", onPress: () => run(() => recorder.forgetScreens(target.id)) },
                      ]
                    )} />
                )}
              </View>
            )}

            {/* Saved recordings */}
            <Text style={styles.section}>Saved recordings</Text>
            {recordings.length === 0 && (
              <Text style={styles.subheading}>Verified actions appear here after you stop recording.</Text>
            )}
            {recordings.map(item => (
              <View style={styles.card} key={item.id}>
                <Text style={styles.cardTitle}>{item.name}</Text>
                <Text style={styles.copy}>{item.count} {item.count === 1 ? "action" : "actions"} · {item.target}</Text>
                <View style={styles.row}>
                  <Button label="Replay" disabled={!state.connected || !idle || busy}
                    onPress={() => run(() => recorder.replay(item.id))} />
                  <Button label="Rename" secondary disabled={!idle || busy}
                    onPress={() => { setRename(item); setTitle(item.name); }} />
                  <Button label="Delete" secondary disabled={busy || (!idle && !unsaved)}
                    onPress={() => remove(item)} />
                </View>
              </View>
            ))}
          </>
        )}
      </ScrollView>

      {/* Floating control panel */}
      {showPanel && (
        <Animated.View style={[styles.panel, { transform: panPos.getTranslateTransform() }]}>
          <View style={styles.panelHandle} {...panResponder.panHandlers}>
            <Text style={styles.panelTitle}>● Recording</Text>
            <Text style={styles.panelDuration}>{formatDuration(elapsed)}</Text>
          </View>
          <Text style={styles.panelCount}>
            {state.count} {state.count === 1 ? "action" : "actions"} captured
          </Text>
          <Text style={styles.panelStatus} numberOfLines={2}>{state.message}</Text>
          <View style={styles.panelRow}>
            {(recording || paused) && (
              <Pressable style={[styles.panelBtn, styles.panelBtnPrimary]}
                disabled={busy} onPress={() => run(recorder.pause)}>
                <Text style={styles.panelBtnText}>{paused ? "Resume" : "Pause"}</Text>
              </Pressable>
            )}
            {(recording || paused || unsaved) && (
              <Pressable style={[styles.panelBtn, styles.panelBtnStop]}
                disabled={busy} onPress={handleStop}>
                <Text style={styles.panelBtnText}>Stop</Text>
              </Pressable>
            )}
            <Pressable style={[styles.panelBtn, styles.panelBtnClose]}
              onPress={handleClose}>
              <Text style={styles.panelBtnText}>Close</Text>
            </Pressable>
          </View>
        </Animated.View>
      )}

      {/* App chooser modal */}
      <Modal visible={chooser} animationType="slide" onRequestClose={() => setChooser(false)}>
        <View style={styles.dialog}>
          <Text style={styles.cardTitle}>Choose your authorized test app</Text>
          <ScrollView style={styles.appList}>
            {apps.map(app => (
              <Pressable accessibilityRole="button" key={app.id} style={styles.app} onPress={() => choose(app)}>
                <Text style={styles.target}>{app.label}</Text>
                <Text style={styles.copy}>{app.id}</Text>
              </Pressable>
            ))}
            {!apps.length && <Text style={styles.copy}>No eligible installed apps were found.</Text>}
          </ScrollView>
          <Button label="Cancel" secondary onPress={() => setChooser(false)} />
        </View>
      </Modal>

      {/* Rename modal */}
      <Modal visible={!!rename} animationType="fade" transparent onRequestClose={() => setRename(null)}>
        <View style={styles.scrim}>
          <View style={[styles.card, styles.renameCard]}>
            <Text style={styles.cardTitle}>Rename recording</Text>
            <TextInput accessibilityLabel="Recording name" value={title} onChangeText={setTitle}
              style={styles.input} maxLength={80} />
            <View style={styles.row}>
              <Button label="Save name" disabled={!title.trim() || busy}
                onPress={() => run(async () => { await recorder.rename(rename.id, title); setRename(null); })} />
              <Button label="Cancel" secondary onPress={() => setRename(null)} />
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
  content: { padding: 20, paddingBottom: 60, gap: 13 },
  heading: { color: "#f5faf5", fontSize: 34, fontWeight: "800" },
  subheading: { color: "#c9dcd3", fontSize: 15, lineHeight: 22 },
  hint: { color: "#90ae9e", fontSize: 13, lineHeight: 18 },
  card: { backgroundColor: "#f5f8f2", borderRadius: 16, padding: 16, gap: 10 },
  cardTitle: { color: "#152e26", fontSize: 19, fontWeight: "700" },
  section: { color: "#f5faf5", fontSize: 22, fontWeight: "700" },
  sectionRow: { flexDirection: "row", alignItems: "center", justifyContent: "space-between", marginTop: 8 },
  chevron: { color: "#c9dcd3", fontSize: 16 },
  copy: { color: "#405b50", fontSize: 14, lineHeight: 20 },
  target: { color: "#17392c", fontSize: 15, fontWeight: "600" },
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
  // Floating panel
  panel: {
    position: "absolute", bottom: 32, right: 16,
    backgroundColor: "#0f2820", borderRadius: 18,
    padding: 14, gap: 8, minWidth: 220,
    shadowColor: "#000", shadowOffset: { width: 0, height: 4 },
    shadowOpacity: 0.4, shadowRadius: 10, elevation: 12,
  },
  panelHandle: { flexDirection: "row", justifyContent: "space-between", alignItems: "center" },
  panelTitle: { color: "#e05555", fontWeight: "800", fontSize: 14 },
  panelDuration: { color: "#f5faf5", fontWeight: "700", fontSize: 20, fontVariant: ["tabular-nums"] },
  panelCount: { color: "#90ae9e", fontSize: 13 },
  panelStatus: { color: "#c9dcd3", fontSize: 12, lineHeight: 17 },
  panelRow: { flexDirection: "row", gap: 8, marginTop: 4 },
  panelBtn: { flex: 1, borderRadius: 10, paddingVertical: 10, alignItems: "center" },
  panelBtnPrimary: { backgroundColor: "#195847" },
  panelBtnStop: { backgroundColor: "#7a3010" },
  panelBtnClose: { backgroundColor: "#2a3d35" },
  panelBtnText: { color: "#fff", fontWeight: "700", fontSize: 13 },
  // Modals
  dialog: { flex: 1, padding: 24, paddingTop: (StatusBar.currentHeight ?? 0) + 18, backgroundColor: "#f5f8f2", gap: 12 },
  appList: { flex: 1 },
  app: { borderBottomWidth: StyleSheet.hairlineWidth, borderColor: "#90ae9e", paddingVertical: 12 },
  scrim: { flex: 1, backgroundColor: "#0008", justifyContent: "center", padding: 24 },
  renameCard: { gap: 16 },
  input: { borderColor: "#90ae9e", borderWidth: 1, borderRadius: 8, color: "#132723", padding: 12 },
});
