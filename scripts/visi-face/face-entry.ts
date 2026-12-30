// What the app asks of the face. Built with visi's render core into app/src/main/assets/visi/visi-face.js
// by build.mjs. The Kotlin side calls these from face.html's window.AuraFace.
//
//   open(head, body, mode?)                  make the figure ("peek" or "full"), without drawing it
//   init()                                   the page is up: draw it, and tell the app how much room it needs
//   apply({ head, body, activity, feeling }) a state to show; only what has changed is played
//   setMode("peek" | "full")                 switch between edge-peeking crop and full floating bust
//   accent("hard-nod")                       one gesture
//   target({ x: 0.4, y: -0.2 }) / target(null) gaze target (-1..1, +x right, +y up) or forward
//   voice(0.4) / voice(null)                 how loud the voice is just now
//   pause() / resume()                       drawing slows to a frame a second, and goes back
//
// In "peek" mode (default, used by PetCompanionOverlay), the canvas is taller than the view so the body
// runs out past the bottom edge. In "full" mode (used by VisiCompanion roaming pet), the whole head and
// softly fading torso are shown without cutting the body off.
import { mount, type Mounted } from "visi:render.ts";
import { createVisi, type VisiStore } from "visi:state.ts";
import { FIGURE_NAMES, HEAD_LIFT, PAIRS, figureFor } from "visi:parts/figure.ts";
import { HEAD_NAMES } from "visi:parts/heads.ts";
import { BODY_NAMES } from "visi:parts/bodies.ts";
import { unitPx } from "visi:attention.ts";

type Point = { pleasure: number; arousal: number; dominance: number };
type State = { head?: string; body?: string; activity?: string; feeling?: Point | null };
type Metrics = { h: number; cx: number; cy: number; rx: number; ry: number };
type Host = {
  ready(): void;
  metrics(json: string): void;
  error(message: string): void;
};

declare global {
  interface Window {
    AuraFace?: FaceApi;
    AndroidBridge?: Host;
  }
}

export type FaceMode = "peek" | "full";
export type FaceApi = {
  open(head: string, body: string, mode?: FaceMode): void;
  init(): void;
  apply(state: State): void;
  setMode(mode: FaceMode): void;
  accent(kind: string): void;
  target(pos: { x: number; y: number } | null): void;
  voice(level: number | null): void;
  pause(): void;
  resume(): void;
  read(): { head: string; body: string; activity: string; feeling: Point | null; mode?: FaceMode };
  names(): { figures: string[]; heads: string[]; bodies: string[]; pairs: number };
};

/** How much of the body stays on screen below the shoulders, in figure units. The bust fades out from 0.23, so this edge is solid. */
const BODY_SHOWN = 0.19;
/** What the view's width is next to the figure: the canvas holds the whole bust. */
const CANVAS_TALLER = 1.25;
/** Full floating bust canvas aspect ratio so sprouts, bounce and soft bottom fade never clip. */
const FULL_CANVAS_TALLER = 1.32;

let visi: VisiStore | null = null;
let mounted: Mounted | null = null;
let canvas: HTMLCanvasElement | null = null;
let box: HTMLElement | null = null;
let paused = false;
let faceMode: FaceMode = "peek";

const host = (): Host | undefined => window.AndroidBridge;
const report = (what: string, error: unknown) => host()?.error(`${what}: ${error instanceof Error ? error.message : String(error)}`);
const near = (a: number, b: number) => Math.abs(a - b) < 1e-4;

// A paused page keeps its loop, a frame a second, so nothing has to be restarted to wake it.
const frame: typeof requestAnimationFrame = window.requestAnimationFrame
  ? window.requestAnimationFrame.bind(window)
  : (callback) => setTimeout(() => callback(Date.now()), 16) as unknown as number;
window.requestAnimationFrame = ((callback: FrameRequestCallback) =>
  paused ? window.setTimeout(() => callback(performance.now()), 1000) : frame(callback)) as typeof window.requestAnimationFrame;

function open(head: string, body: string, mode?: FaceMode): void {
  if (mode === "full" || mode === "peek") faceMode = mode;
  if (visi) return;
  // The head faces the viewer and does not follow a finger, and the figure stays a figure while it works:
  // a ball has no body to lean in from the edge.
  visi = createVisi({ head: head as never, body: body as never, followPointer: false, ballWhileWorking: false, restingMood: "warm" });
}

function setMode(mode: FaceMode): void {
  if (mode !== "full" && mode !== "peek") return;
  if (faceMode === mode) return;
  faceMode = mode;
  layout();
}

/** Places the canvas in the view, and tells the app how tall the view is and where the head is. */
function layout(): void {
  if (!canvas || !box || !visi) return;
  const width = box.clientWidth || 150;
  const figure = figureFor({ head: visi.state.head, body: visi.state.body });
  if (faceMode === "full") {
    const tall = Math.round(width * FULL_CANVAS_TALLER);
    const unit = unitPx({ width, height: tall });
    canvas.style.width = `${width}px`;
    canvas.style.height = `${tall}px`;
    canvas.style.top = "0px";
    box.style.height = `${tall}px`;
    const metrics: Metrics = {
      h: tall,
      cx: width / 2,
      cy: tall / 2 - HEAD_LIFT * unit,
      rx: figure.wide * unit * 1.3,
      ry: figure.half * unit * 1.15,
    };
    host()?.metrics(JSON.stringify(metrics));
    return;
  }
  const tall = Math.round(width * CANVAS_TALLER);
  const unit = unitPx({ width, height: tall });
  // Room above the crown for a bounce and for what grows out of the head.
  const room = (0.14 + 0.6 * figure.half) * unit;
  const crown = tall / 2 - (HEAD_LIFT + figure.half) * unit;
  const top = room - crown;
  const cut = tall / 2 - (HEAD_LIFT + figure.top - BODY_SHOWN) * unit + top;
  canvas.style.width = `${width}px`;
  canvas.style.height = `${tall}px`;
  canvas.style.top = `${top}px`;
  box.style.height = `${Math.round(cut)}px`;
  const metrics: Metrics = {
    h: Math.round(cut),
    cx: width / 2,
    cy: top + tall / 2 - HEAD_LIFT * unit,
    rx: figure.wide * unit * 1.3,
    ry: figure.half * unit * 1.15,
  };
  host()?.metrics(JSON.stringify(metrics));
}

function init(): void {
  if (mounted || !visi) return;
  try {
    box = document.getElementById("face");
    canvas = document.createElement("canvas");
    box?.appendChild(canvas);
    layout();
    mounted = mount(canvas, visi);
    window.addEventListener("resize", layout);
    host()?.ready();
  } catch (error) {
    report("init", error);
  }
}

function apply(state: State): void {
  if (!visi) return;
  try {
    const head = state.head ?? visi.state.head;
    const body = state.body ?? visi.state.body;
    if (head !== visi.state.head || body !== visi.state.body) {
      visi.character({ head, body } as never);
      layout();
    }
    const activity = state.activity ?? visi.state.activity;
    if (activity !== visi.state.activity) {
      if (activity === "idle") visi.idle();
      else if (activity === "listening") visi.listen();
      else if (activity === "thinking") visi.think();
      else if (activity === "speaking") visi.speak();
      else visi.work();
    }
    const wanted = state.feeling ?? null;
    const playing = visi.state.feeling;
    if (wanted === null) {
      if (playing !== null) visi.feel(null);
    } else if (
      !playing ||
      !near(playing.pleasure, wanted.pleasure) ||
      !near(playing.arousal, wanted.arousal) ||
      !near(playing.dominance, wanted.dominance)
    ) {
      // A reply's tone can change every few hundred letters, so the move into a feeling is brisk and its motion settles.
      visi.feel({ pleasure: wanted.pleasure, arousal: wanted.arousal, dominance: wanted.dominance }, { over: 0.6, settleMotion: true });
    }
  } catch (error) {
    report("apply", error);
  }
}

// A gesture asked for at the wrong moment is dropped by visi itself; only an unknown name throws.
const accent = (kind: string): void => {
  try {
    visi?.accent(kind as never);
  } catch (error) {
    report("accent", error);
  }
};

const target = (pos: { x: number; y: number } | null): void => {
  try {
    if (!mounted) return;
    if (pos === null) {
      mounted.update({ target: null });
    } else {
      const x = Math.max(-1, Math.min(1, Number(pos.x) || 0));
      const y = Math.max(-1, Math.min(1, Number(pos.y) || 0));
      mounted.update({ target: { x, y } });
    }
  } catch (error) {
    report("target", error);
  }
};

const voice = (level: number | null): void => {
  try {
    visi?.voice(level);
  } catch (error) {
    report("voice", error);
  }
};

const api: FaceApi = {
  open,
  init,
  apply,
  setMode,
  accent,
  target,
  voice,
  pause() {
    paused = true;
  },
  resume() {
    paused = false;
  },
  read: () => {
    const state = visi?.state;
    const { pleasure, arousal, dominance } = state?.feeling ?? { pleasure: 0, arousal: 0, dominance: 0 };
    return {
      head: state?.head ?? "",
      body: state?.body ?? "",
      activity: state?.activity ?? "idle",
      feeling: state?.feeling ? { pleasure, arousal, dominance } : null,
      mode: faceMode,
    };
  },
  names: () => ({ figures: [...FIGURE_NAMES], heads: [...HEAD_NAMES], bodies: [...BODY_NAMES], pairs: PAIRS.length }),
};

window.AuraFace = api;
