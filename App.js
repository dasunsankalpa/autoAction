import React, { useEffect, useRef, useState } from "react";
import { requireOptionalNativeModule } from "expo";
import {
  Alert, AppState, Modal, Pressable, ScrollView, StatusBar, StyleSheet, Text, TextInput, View,
} from "react-native";

const recorder = requireOptionalNativeModule("ActionRecorder");
const initial = { connected: false, mode: "idle", message: "Enable the Android accessibility service to begin." };

function Button({ label, onPress, disabled = false, secondary = false }) {
  return <Pressable accessibilityRole="button" accessibilityState={{ disabled }}
    disabled={disabled} onPress={onPress} style={[
      styles.button, secondary && styles.secondary, disabled && styles.disabled,
    ]}>
    <Text style={[styles.buttonText, secondary && styles.secondaryText, disabled && styles.disabledText]}>{label}</Text>
  </Pressable>;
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
  const operation = useRef(false);
  const lastMode = useRef("idle");
  const currentTarget = useRef(null);
  const idle = state.mode === "idle";
  const playing = state.mode === "replaying" || state.mode === "paused";

  async function refreshList() {
    const packageName = currentTarget.current;
    const [list, count] = await Promise.all([
      recorder.recordings(), packageName ? recorder.approvalCount(packageName) : 0,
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
          if (status.mode === "idle" || status.mode === "unsaved") await refreshList();
        }
      } catch (failure) {
        if (subscribed) setError(failure.message);
      } finally {
        pending = false;
      }
    }
    refreshList().catch(failure => { if (subscribed) setError(failure.message); });
    void refresh();
    const timer = setInterval(refresh, 450);
    const appState = AppState.addEventListener("change", mode => {
      if (mode === "active") {
        void refresh();
        refreshList().catch(failure => { if (subscribed) setError(failure.message); });
      }
    });
    return () => {
      subscribed = false;
      clearInterval(timer);
      appState.remove();
    };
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
    } catch (failure) {
      setError(failure.message);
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
    Alert.alert("Approve test screens",
      "Only approve screens containing test data. Skip login, payment, account, and custom PIN screens.",
      [{ text: "Cancel", style: "cancel" }, {
        text: "Continue", onPress: () => run(() => recorder.approveScreens(target.id)),
      }]);
  }

  function remove(item) {
    Alert.alert("Delete recording", `Permanently delete “${item.name}”?`, [
      { text: "Cancel", style: "cancel" },
      { text: "Delete", style: "destructive", onPress: () => run(() => recorder.delete(item.id)) },
    ]);
  }

  return <View style={styles.screen}>
    <StatusBar barStyle="light-content" backgroundColor="#132723" />
    <ScrollView contentContainerStyle={styles.content} keyboardShouldPersistTaps="handled">
      <Text style={styles.heading}>Action Recorder</Text>
      <Text style={styles.subheading}>Record and replay supported actions in approved Android test screens.</Text>

      {!recorder ? <View style={styles.card}>
        <Text style={styles.cardTitle}>Native build required</Text>
        <Text style={styles.copy}>Open an Android build containing the Action Recorder module to record and replay.</Text>
      </View> : <>
        <View style={styles.card}>
          <Text style={styles.cardTitle}>Test session</Text>
          <Text style={styles.copy} accessibilityLiveRegion="polite">{error || state.message}</Text>
          {!state.connected && <Button label="Accessibility settings" onPress={() => run(recorder.openSettings)} disabled={busy} />}
          <Text style={styles.target}>{target ? `${target.label} · ${approved} approved ${approved === 1 ? "screen" : "screens"}` : "No test app selected"}</Text>
          <View style={styles.row}>
            <Button label="Choose test app" secondary disabled={!idle || busy}
              onPress={() => run(async () => { setApps(await recorder.apps()); setChooser(true); })} />
            <Button label="Approve screens" secondary disabled={!target || !state.connected || !idle || busy} onPress={approve} />
          </View>
          {!!approved && <Button label="Forget approved screens" secondary disabled={!idle || busy}
            onPress={() => Alert.alert("Forget approved screens", "This app will need fresh screen approval before recording or replay.", [
              { text: "Cancel", style: "cancel" },
              { text: "Forget", onPress: () => run(() => recorder.forgetScreens(target.id)) },
            ])} />}
          <View style={styles.row}>
            <Button label="Start Recording" disabled={!state.connected || !approved || !idle || busy}
              onPress={() => run(() => recorder.startRecording(target.id))} />
            <Button label={state.mode === "unsaved" ? "Retry Save" : "Stop Recording"} secondary
              disabled={busy || !["recording", "arming_record", "unsaved"].includes(state.mode)} onPress={() => run(recorder.stop)} />
          </View>
          {(playing || state.mode === "arming_replay" || state.mode === "approving") && <View style={styles.row}>
            {playing && <Button label={state.mode === "paused" ? "Resume" : "Pause"} secondary disabled={busy} onPress={() => run(recorder.pause)} />}
            <Button label={state.mode === "approving" ? "Cancel approval" : "Stop Replay"} secondary disabled={busy} onPress={() => run(recorder.stop)} />
          </View>}
        </View>

        <Text style={styles.section}>Saved recordings</Text>
        {recordings.length === 0 && <Text style={styles.subheading}>Verified actions appear here after you stop recording.</Text>}
        {recordings.map(item => <View style={styles.card} key={item.id}>
          <Text style={styles.cardTitle}>{item.name}</Text>
          <Text style={styles.copy}>{item.count} {item.count === 1 ? "action" : "actions"} · {item.target}</Text>
          <View style={styles.row}>
            <Button label="Replay" disabled={!state.connected || !idle || busy} onPress={() => run(() => recorder.replay(item.id))} />
            <Button label="Rename" secondary disabled={!idle || busy} onPress={() => { setRename(item); setTitle(item.name); }} />
            <Button label="Delete" secondary disabled={busy || (!idle && state.mode !== "unsaved")} onPress={() => remove(item)} />
          </View>
        </View>)}
      </>}
    </ScrollView>

    <Modal visible={chooser} animationType="slide" onRequestClose={() => setChooser(false)}>
      <View style={styles.dialog}>
        <Text style={styles.cardTitle}>Choose your authorized test app</Text>
        <ScrollView style={styles.appList}>
          {apps.map(app => <Pressable accessibilityRole="button" key={app.id} style={styles.app} onPress={() => choose(app)}>
            <Text style={styles.target}>{app.label}</Text><Text style={styles.copy}>{app.id}</Text>
          </Pressable>)}
          {!apps.length && <Text style={styles.copy}>No eligible installed apps were found.</Text>}
        </ScrollView>
        <Button label="Cancel" secondary onPress={() => setChooser(false)} />
      </View>
    </Modal>

    <Modal visible={!!rename} animationType="fade" transparent onRequestClose={() => setRename(null)}>
      <View style={styles.scrim}><View style={[styles.card, styles.rename]}>
        <Text style={styles.cardTitle}>Rename recording</Text>
        <TextInput accessibilityLabel="Recording name" value={title} onChangeText={setTitle} style={styles.input} maxLength={80} />
        <View style={styles.row}>
          <Button label="Save name" disabled={!title.trim() || busy} onPress={() => run(async () => {
            await recorder.rename(rename.id, title);
            setRename(null);
          })} />
          <Button label="Cancel" secondary onPress={() => setRename(null)} />
        </View>
      </View></View>
    </Modal>
  </View>;
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: "#132723", paddingTop: StatusBar.currentHeight ?? 0 },
  content: { padding: 20, paddingBottom: 46, gap: 13 },
  heading: { color: "#f5faf5", fontSize: 34, fontWeight: "800" },
  subheading: { color: "#c9dcd3", fontSize: 15, lineHeight: 22 },
  card: { backgroundColor: "#f5f8f2", borderRadius: 16, padding: 16, gap: 10 },
  cardTitle: { color: "#152e26", fontSize: 19, fontWeight: "700" },
  section: { color: "#f5faf5", fontSize: 22, fontWeight: "700", marginTop: 8 },
  copy: { color: "#405b50", fontSize: 14, lineHeight: 20 },
  target: { color: "#17392c", fontSize: 15, fontWeight: "600" },
  row: { flexDirection: "row", flexWrap: "wrap", gap: 8 },
  button: { backgroundColor: "#195847", borderRadius: 10, paddingHorizontal: 14, paddingVertical: 11, alignSelf: "flex-start" },
  secondary: { backgroundColor: "#dbeae1" },
  disabled: { backgroundColor: "#e1e6df" },
  buttonText: { color: "#fff", fontWeight: "700" },
  secondaryText: { color: "#194b3d" },
  disabledText: { color: "#526057" },
  dialog: { flex: 1, padding: 24, paddingTop: (StatusBar.currentHeight ?? 0) + 18, backgroundColor: "#f5f8f2", gap: 12 },
  appList: { flex: 1 },
  app: { borderBottomWidth: StyleSheet.hairlineWidth, borderColor: "#90ae9e", paddingVertical: 12 },
  scrim: { flex: 1, backgroundColor: "#0008", justifyContent: "center", padding: 24 },
  rename: { gap: 16 },
  input: { borderColor: "#90ae9e", borderWidth: 1, borderRadius: 8, color: "#132723", padding: 12 },
});
