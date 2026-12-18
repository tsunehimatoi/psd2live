// TypeScript declarations for p2l-runtime WebAssembly + WebGL player. MIT License.

export interface P2LParameterRange {
  id: string;
  min: number;
  max: number;
  defaultValue: number;
}

export interface P2LBoneFrame {
  id: string;
  x: number;
  y: number;
  angle: number;
  scaleX: number;
  scaleY: number;
}

export interface P2LLayout {
  width: number;
  height: number;
  centerX: number;
  centerY: number;
  scale: number;
}

export interface P2LPoint {
  x: number;
  y: number;
}

export class P2LPlayer {
  /** Loads the WebAssembly runtime and a rig file from URLs and starts drawing on `canvas`. */
  static create(
    canvas: HTMLCanvasElement,
    wasmUrl: string | URL,
    rigUrl: string | URL
  ): Promise<P2LPlayer>;

  /** Creates a player from an already-instantiated WebAssembly runtime's exports and rig bytes (not started). */
  static fromBytes(
    canvas: HTMLCanvasElement,
    runtime: WebAssembly.Exports,
    bytes: Uint8Array
  ): Promise<P2LPlayer>;

  constructor(
    canvas: HTMLCanvasElement,
    runtime: WebAssembly.Exports,
    bytes: Uint8Array
  );

  readonly canvas: HTMLCanvasElement;
  readonly rt: WebAssembly.Exports;
  readonly rig: number;
  readonly width: number;
  readonly height: number;
  readonly parameters: string[];
  readonly clips: string[];
  readonly expressions: string[];
  readonly hitAreas: string[];
  readonly advancedAvailable: number;

  parameterRanges(): P2LParameterRange[];
  parameterValues(): Float32Array;
  meshVertices(meshIndex: number): Float32Array;
  hitAreaMeshes(hitAreaIndex: number): number[];
  boneFrames(): P2LBoneFrame[];
  poseGroups(): number[];
  showPose(group: number, entry: number): void;
  resetSimulation(): void;
  wind(x: number, y: number): void;
  behaviors(flags: number): void;
  layout(): P2LLayout;

  play(id: string): void;
  expression(id: string): void;
  setAdvanced(features: number): void;
  toRig(clientX: number, clientY: number): P2LPoint;
  hitTest(clientX: number, clientY: number): string;
  lookAt(x: number, y: number): void;
  lipSync(level: number): void;
  setParameter(id: string, value: number): void;

  start(): void;
  stop(): void;
  update(dt: number): void;
  draw(): void;
  dispose(): void;
}
