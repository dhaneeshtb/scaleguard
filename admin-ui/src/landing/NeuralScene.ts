/**
 * "Neural Cathedral": a glowing neuron whose impulses sweep in along its dendrites and out along its axons,
 * rendered into a landing hero's canvas (the admin UI's landing page, and scaleguard.dev via landing-ui/js/neuron.js). Ported from the supplied Three.js r160 scene; changes for
 * embedding: sized to the canvas (not the window), pointer measured against the canvas, background and fog
 * tinted to the hero's navy so the panel blends with the page, and everything is disposed on unmount.
 * Loaded lazily (dynamic import) so three.js stays out of the admin bundle.
 */
import * as THREE from "three";
import { OrbitControls } from "three/examples/jsm/controls/OrbitControls.js";
import { EffectComposer } from "three/examples/jsm/postprocessing/EffectComposer.js";
import { RenderPass } from "three/examples/jsm/postprocessing/RenderPass.js";
import { UnrealBloomPass } from "three/examples/jsm/postprocessing/UnrealBloomPass.js";
import { ShaderPass } from "three/examples/jsm/postprocessing/ShaderPass.js";

const CONFIG = Object.freeze({
    somaRadius: 4.0,
    dendriteTrees: 14,
    axonTrees: 4,
    maxDistDendrite: 35.0,
    maxDistAxon: 50.0,
    sway: 2.4,
    pointerRadius: 0.3,
    pointerStrength: 1.6,
    background: 0x020617, // slate-950, the page (and sign-in) background, so the scene has no edge
    colors: {
        cyan: new THREE.Color("#22e9ff"),
        blue: new THREE.Color("#0a2f8c"),
        gold: new THREE.Color("#ffbe2e"),
        orange: new THREE.Color("#ff5a1f"),
        magenta: new THREE.Color("#ff2d8f"),
        violet: new THREE.Color("#7a3bff"),
        teal: new THREE.Color("#12ffc6"),
    },
});

const shaderNoise = `
    vec3 mod289(vec3 x) { return x - floor(x * (1.0 / 289.0)) * 289.0; }
    vec4 mod289(vec4 x) { return x - floor(x * (1.0 / 289.0)) * 289.0; }
    vec4 permute(vec4 x) { return mod289(((x*34.0)+1.0)*x); }
    vec4 taylorInvSqrt(vec4 r) { return 1.79284291400159 - 0.85373472095314 * r; }
    float snoise(vec3 v) {
        const vec2  C = vec2(1.0/6.0, 1.0/3.0) ;
        const vec4  D = vec4(0.0, 0.5, 1.0, 2.0);
        vec3 i  = floor(v + dot(v, C.yyy) );
        vec3 x0 = v - i + dot(i, C.xxx) ;
        vec3 g = step(x0.yzx, x0.xyz);
        vec3 l = 1.0 - g;
        vec3 i1 = min( g.xyz, l.zxy );
        vec3 i2 = max( g.xyz, l.zxy );
        vec3 x1 = x0 - i1 + C.xxx;
        vec3 x2 = x0 - i2 + C.yyy;
        vec3 x3 = x0 - D.yyy;
        i = mod289(i);
        vec4 p = permute( permute( permute(
                    i.z + vec4(0.0, i1.z, i2.z, 1.0 ))
                + i.y + vec4(0.0, i1.y, i2.y, 1.0 ))
                + i.x + vec4(0.0, i1.x, i2.x, 1.0 ));
        float n_ = 0.142857142857;
        vec3  ns = n_ * D.wyz - D.xzx;
        vec4 j = p - 49.0 * floor(p * ns.z * ns.z);
        vec4 x_ = floor(j * ns.z);
        vec4 y_ = floor(j - 7.0 * x_ );
        vec4 x = x_ *ns.x + ns.yyyy;
        vec4 y = y_ *ns.x + ns.yyyy;
        vec4 h = 1.0 - abs(x) - abs(y);
        vec4 b0 = vec4( x.xy, y.xy );
        vec4 b1 = vec4( x.zw, y.zw );
        vec4 s0 = floor(b0)*2.0 + 1.0;
        vec4 s1 = floor(b1)*2.0 + 1.0;
        vec4 sh = -step(h, vec4(0.0));
        vec4 a0 = b0.xzyw + s0.xzyw*sh.xxyy ;
        vec4 a1 = b1.xzyw + s1.xzyw*sh.zzww ;
        vec3 p0 = vec3(a0.xy,h.x);
        vec3 p1 = vec3(a0.zw,h.y);
        vec3 p2 = vec3(a1.xy,h.z);
        vec3 p3 = vec3(a1.zw,h.w);
        vec4 norm = taylorInvSqrt(vec4(dot(p0,p0), dot(p1,p1), dot(p2, p2), dot(p3,p3)));
        p0 *= norm.x;
        p1 *= norm.y;
        p2 *= norm.z;
        p3 *= norm.w;
        vec4 m = max(0.6 - vec4(dot(x0,x0), dot(x1,x1), dot(x2,x2), dot(x3,x3)), 0.0);
        m = m * m;
        return 42.0 * dot( m*m, vec4( dot(p0,x0), dot(p1,x1), dot(p2,x2), dot(p3,x3) ) );
    }
    float fbm(vec3 p) {
        float f = 0.0;
        float amp = 0.5;
        for (int i = 0; i < 4; i++) {
            f += amp * snoise(p);
            p *= 2.03;
            amp *= 0.5;
        }
        return f;
    }
`;

// Shared organic sway — tentacles undulate more toward their tips, anchored at the soma.
const shaderSway = `
    vec3 applySway(vec3 p, float t, float somaR, float amp) {
        float distC = length(p);
        float tipf = smoothstep(somaR, 42.0, distC);
        vec3 flow = vec3(
            snoise(p * 0.045 + t * 0.22),
            snoise(p * 0.045 + t * 0.22 + 19.1),
            snoise(p * 0.045 + t * 0.22 + 41.7)
        );
        flow += 0.4 * vec3(
            sin(t * 0.25 + p.y * 0.08),
            sin(t * 0.21 + p.z * 0.08),
            sin(t * 0.19 + p.x * 0.08)
        );
        return p + flow * tipf * amp;
    }
`;

/** Starts the scene on the canvas; returns a function that stops it and frees the GPU resources. */
export function startNeuralScene(canvas: HTMLCanvasElement, opts: { shiftX?: number; background?: number } = {}): () => void {
    const background = opts.background ?? CONFIG.background; // match the page behind the canvas
    const shiftX = opts.shiftX ?? 0; // share of the width to move the neuron right, clearing room for the text
    const reduceMotion = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    const size = () => ({ w: Math.max(1, canvas.clientWidth), h: Math.max(1, canvas.clientHeight) });
    let { w, h } = size();

    const STATE = { phase: 0, progress: 0, isAnimating: false };

    const uniforms = {
        uTime: { value: 0 },
        uPhase: { value: 0 },
        uProgress: { value: 0 },
        uColCyan: { value: CONFIG.colors.cyan },
        uColBlue: { value: CONFIG.colors.blue },
        uColGold: { value: CONFIG.colors.gold },
        uColOrange: { value: CONFIG.colors.orange },
        uColMagenta: { value: CONFIG.colors.magenta },
        uColViolet: { value: CONFIG.colors.violet },
        uColTeal: { value: CONFIG.colors.teal },
        uSomaRadius: { value: CONFIG.somaRadius },
        uMaxDistDendrite: { value: CONFIG.maxDistDendrite },
        uMaxDistAxon: { value: CONFIG.maxDistAxon },
        uSway: { value: CONFIG.sway },
        uMouse: { value: new THREE.Vector2(10, 10) },
        uAspect: { value: w / h },
        uPointerRadius: { value: CONFIG.pointerRadius },
        uPointerStrength: { value: CONFIG.pointerStrength },
    };

    const scene = new THREE.Scene();
    scene.background = new THREE.Color(background);
    scene.fog = new THREE.FogExp2(background, 0.015);

    const desktopCameraPosition = new THREE.Vector3(56, 38, 76);
    const mobileCameraPosition = new THREE.Vector3(56, 40, 100);

    const camera = new THREE.PerspectiveCamera(45, w / h, 0.1, 500);
    camera.position.copy(desktopCameraPosition);

    const renderer = new THREE.WebGLRenderer({ canvas, antialias: true, powerPreference: "high-performance" });
    renderer.setPixelRatio(Math.min(window.devicePixelRatio, 2));
    renderer.setSize(w, h, false);
    renderer.toneMapping = THREE.ACESFilmicToneMapping;
    renderer.toneMappingExposure = 1.15;

    const composer = new EffectComposer(renderer);
    composer.addPass(new RenderPass(scene, camera));

    const REST_BLOOM = 0.6;
    const bloomPass = new UnrealBloomPass(new THREE.Vector2(w, h), REST_BLOOM, 0.6, 0.0);
    composer.addPass(bloomPass);

    const GradeShader = {
        uniforms: { tDiffuse: { value: null }, uTime: { value: 0 } },
        vertexShader: `
            varying vec2 vUv;
            void main() {
                vUv = uv;
                gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.0);
            }
        `,
        fragmentShader: `
            uniform sampler2D tDiffuse;
            uniform float uTime;
            varying vec2 vUv;
            void main() {
                vec2 uv = vUv;
                vec2 c = uv - 0.5;
                float d = dot(c, c);
                float ca = d * 0.0075;
                vec3 col;
                col.r = texture2D(tDiffuse, uv + c * ca).r;
                col.g = texture2D(tDiffuse, uv).g;
                col.b = texture2D(tDiffuse, uv - c * ca).b;
                float l = dot(col, vec3(0.299, 0.587, 0.114));
                col = mix(vec3(l), col, 1.14);
                col = pow(max(col, 0.0), vec3(0.94));
                col *= 1.0 - d * 0.28;
                float g = fract(sin(dot(uv, vec2(12.9898, 78.233)) + uTime) * 43758.5453);
                col += (g - 0.5) * 0.022;
                gl_FragColor = vec4(col, 1.0);
            }
        `,
    };
    const gradePass = new ShaderPass(GradeShader);
    composer.addPass(gradePass);

    const controls = new OrbitControls(camera, canvas);
    controls.enableDamping = true;
    controls.dampingFactor = 0.04;
    controls.autoRotate = !reduceMotion;
    controls.autoRotateSpeed = 0.6;
    controls.enablePan = false;
    controls.enableZoom = false; // the page scrolls; the wheel must not zoom the scene
    controls.minDistance = 15;
    controls.maxDistance = 120;

    const isCompact = () => w <= 720 || window.matchMedia("(pointer: coarse)").matches;

    function applyResponsiveScene(resetCamera = false) {
        ({ w, h } = size());
        const compact = isCompact();
        const target = compact ? mobileCameraPosition : desktopCameraPosition;
        camera.aspect = w / h;
        camera.fov = compact ? 52 : 45;
        if (shiftX && !compact) camera.setViewOffset(w, h, -w * shiftX, 0, w, h);
        else camera.clearViewOffset();
        camera.updateProjectionMatrix();
        uniforms.uAspect.value = w / h;
        renderer.setPixelRatio(Math.min(window.devicePixelRatio, compact ? 1.5 : 2));
        renderer.setSize(w, h, false);
        composer.setSize(w, h);
        controls.minDistance = compact ? 24 : 15;
        controls.maxDistance = compact ? 140 : 120;
        if (resetCamera) camera.position.copy(target);
        else if (compact && camera.position.length() < target.length() * 0.8) camera.position.setLength(target.length());
        controls.update();
    }
    applyResponsiveScene(true);

    const somaMaterial = new THREE.ShaderMaterial({
        uniforms,
        transparent: true,
        blending: THREE.AdditiveBlending,
        depthWrite: false,
        side: THREE.FrontSide,
        vertexShader: `
            ${shaderNoise}
            uniform float uTime;
            uniform int uPhase;
            uniform float uProgress;
            varying vec3 vNormal;
            varying vec3 vViewPosition;
            varying float vNoise;
            void main() {
                float breathe = 1.0 + sin(uTime * 1.6) * 0.03;
                vec3 pos = position * breathe;
                float lobe = fbm(pos * 0.16 - uTime * 0.12) * 1.0;
                float noise = fbm(pos * 0.4 + uTime * 0.24) * 0.55;
                float ripple = snoise(pos * 1.1 - uTime * 0.6) * 0.14;
                float burst = 0.0;
                if(uPhase == 2) {
                    burst = sin(uProgress * 3.14159) * 0.4;
                }
                pos += normal * (lobe + noise + ripple + burst);
                vNoise = noise;
                vNormal = normalize(normalMatrix * normal);
                vec4 mvPosition = modelViewMatrix * vec4(pos, 1.0);
                vViewPosition = -mvPosition.xyz;
                gl_Position = projectionMatrix * mvPosition;
            }
        `,
        fragmentShader: `
            uniform int uPhase;
            uniform float uProgress;
            uniform float uTime;
            uniform vec3 uColCyan;
            uniform vec3 uColBlue;
            uniform vec3 uColGold;
            uniform vec3 uColMagenta;
            uniform vec3 uColViolet;
            uniform vec3 uColTeal;
            varying vec3 vNormal;
            varying vec3 vViewPosition;
            varying float vNoise;
            void main() {
                vec3 normal = normalize(vNormal);
                vec3 viewDir = normalize(vViewPosition);
                float fresnel = pow(1.0 - max(dot(normal, viewDir), 0.0), 2.5);
                float irid = fresnel + vNoise * 0.25;
                vec3 rim = mix(uColTeal, uColCyan, smoothstep(0.0, 0.5, irid));
                rim = mix(rim, uColViolet, smoothstep(0.45, 0.95, irid));
                rim += uColGold * pow(fresnel, 5.0) * 0.4;
                float beat = 0.5 + 0.5 * sin(uTime * 1.6);
                vec3 body = (uColBlue * 0.5 + uColTeal * (0.35 + beat * 0.25)) * (vNoise * 0.3 + 0.5);
                vec3 color = body * 0.55 + rim * (0.2 + fresnel * fresnel * 1.2);
                if(uPhase == 2) {
                    float intensity = sin(uProgress * 3.14159);
                    color = mix(color, uColGold * 0.8 + uColCyan * 0.3, intensity * fresnel * 0.9);
                    color += uColGold * intensity * (1.0 - fresnel) * 0.16;
                } else if(uPhase == 4) {
                    float intensity = (1.0 - uProgress) * smoothstep(0.0, 0.15, uProgress);
                    color = mix(color, uColMagenta, intensity * fresnel * 1.2);
                }
                gl_FragColor = vec4(color, 0.6 * fresnel + 0.1);
            }
        `,
    });

    const haloMaterial = new THREE.ShaderMaterial({
        uniforms,
        transparent: true,
        blending: THREE.AdditiveBlending,
        depthWrite: false,
        side: THREE.BackSide,
        vertexShader: `
            varying vec3 vNormal;
            varying vec3 vViewPosition;
            void main() {
                vNormal = normalize(normalMatrix * normal);
                vec4 mvPosition = modelViewMatrix * vec4(position, 1.0);
                vViewPosition = -mvPosition.xyz;
                gl_Position = projectionMatrix * mvPosition;
            }
        `,
        fragmentShader: `
            uniform float uTime;
            uniform vec3 uColCyan;
            uniform vec3 uColViolet;
            uniform vec3 uColTeal;
            varying vec3 vNormal;
            varying vec3 vViewPosition;
            void main() {
                vec3 n = normalize(vNormal);
                vec3 v = normalize(vViewPosition);
                float glow = pow(1.0 - max(dot(n, v), 0.0), 2.2);
                float beat = 0.5 + 0.5 * sin(uTime * 1.6);
                vec3 c = mix(uColCyan, uColViolet, 0.5) + uColTeal * 0.08;
                gl_FragColor = vec4(c * glow * (0.5 + beat * 0.3), glow * 0.5);
            }
        `,
    });

    const branchMaterial = new THREE.ShaderMaterial({
        uniforms: Object.assign({}, uniforms, { uIsAxon: { value: 0 } }),
        transparent: true,
        blending: THREE.AdditiveBlending,
        depthWrite: false,
        vertexShader: `
            ${shaderNoise}
            ${shaderSway}
            uniform float uTime;
            uniform float uSomaRadius;
            uniform float uSway;
            uniform vec2 uMouse;
            uniform float uAspect;
            uniform float uPointerRadius;
            uniform float uPointerStrength;
            varying vec3 vWorldPos;
            varying vec3 vNormal;
            varying vec3 vViewPosition;
            varying vec2 vUv;
            varying float vHover;
            void main() {
                vUv = uv;
                vec3 pos = position;
                pos = applySway(pos, uTime, uSomaRadius, uSway);
                float wiggle = snoise(pos * 0.2 + uTime * 0.5) * 0.1;
                pos += normal * wiggle;
                vec4 clip = projectionMatrix * viewMatrix * modelMatrix * vec4(pos, 1.0);
                vec2 md = clip.xy / clip.w - uMouse;
                md.x *= uAspect;
                float hov = 1.0 - smoothstep(0.0, uPointerRadius, length(md));
                vHover = hov;
                pos += normal * hov * uPointerStrength;
                vec4 worldPosition = modelMatrix * vec4(pos, 1.0);
                vWorldPos = worldPosition.xyz;
                vNormal = normalize(normalMatrix * normal);
                vec4 mvPosition = viewMatrix * worldPosition;
                vViewPosition = -mvPosition.xyz;
                gl_Position = projectionMatrix * mvPosition;
            }
        `,
        fragmentShader: `
            ${shaderNoise}
            uniform float uTime;
            uniform int uPhase;
            uniform float uProgress;
            uniform int uIsAxon;
            uniform vec3 uColCyan;
            uniform vec3 uColBlue;
            uniform vec3 uColGold;
            uniform vec3 uColOrange;
            uniform vec3 uColMagenta;
            uniform vec3 uColViolet;
            uniform vec3 uColTeal;
            uniform float uSomaRadius;
            uniform float uMaxDistDendrite;
            uniform float uMaxDistAxon;
            varying vec3 vWorldPos;
            varying vec3 vNormal;
            varying vec3 vViewPosition;
            varying vec2 vUv;
            varying float vHover;
            void main() {
                vec3 normal = normalize(vNormal);
                vec3 viewDir = normalize(vViewPosition);
                float edge = pow(1.0 - abs(vUv.y - 0.5) * 2.0, 2.0);
                float fresnel = pow(1.0 - max(dot(normal, viewDir), 0.0), 2.0);
                float dist = length(vWorldPos);
                vec3 restTint = mix(uColCyan, uColViolet, smoothstep(uSomaRadius, uMaxDistAxon, dist));
                vec3 baseColor = mix(uColBlue * 0.12, restTint * 0.55, fresnel * edge);
                vec3 pulseColor = vec3(0.0);
                float flowNoise = snoise(vec3(vUv.x * 20.0 - uTime * 2.0, vUv.y * 10.0, uTime)) * 0.5 + 0.5;
                float axialFlow = 0.65 + 0.35 * sin(vUv.x * 34.0 - uTime * 8.0);
                float ambient = 0.0;
                for (int i = 0; i < 3; i++) {
                    float fi = float(i);
                    float travel = fract(vUv.x - uTime * (0.13 + fi * 0.06) + fi * 0.37);
                    ambient += smoothstep(0.9, 1.0, travel) * (0.5 - fi * 0.12);
                }
                vec3 ambColor = mix(uColTeal, uColViolet, vUv.x);
                pulseColor += ambColor * ambient * edge * flowNoise * 1.6;
                if (uIsAxon == 0) {
                    if (uPhase == 1) {
                        float currentWaveDist = mix(uMaxDistDendrite, uSomaRadius, uProgress);
                        float head = 1.0 - smoothstep(0.0, 2.3, abs(dist - currentWaveDist));
                        float outerTrail = step(currentWaveDist, dist) * exp(-(dist - currentWaveDist) * 0.18);
                        float mergeGlow = (1.0 - smoothstep(uSomaRadius, uSomaRadius + 8.0, dist)) * smoothstep(0.65, 1.0, uProgress);
                        float pulse = max(head * 1.3, outerTrail * 0.55) + mergeGlow * 0.45;
                        float env = smoothstep(0.0, 0.14, uProgress);
                        pulseColor = uColGold * pulse * flowNoise * axialFlow * 2.1 * env;
                    }
                } else {
                    if (uPhase == 3) {
                        float currentWaveDist = mix(uSomaRadius, uMaxDistAxon + 18.0, uProgress);
                        float head = 1.0 - smoothstep(0.0, 3.4, abs(dist - currentWaveDist));
                        float innerTrail = step(dist, currentWaveDist) * exp(-(currentWaveDist - dist) * 0.1);
                        float somaLaunch = (1.0 - smoothstep(uSomaRadius, uSomaRadius + 7.0, dist)) * (1.0 - smoothstep(0.0, 0.28, uProgress));
                        float pulse = max(head * 1.2, innerTrail * 0.5) + somaLaunch * 0.35;
                        float env = smoothstep(0.0, 0.12, uProgress) * (1.0 - smoothstep(0.82, 1.0, uProgress));
                        pulseColor = (uColOrange + uColGold * 0.45) * pulse * flowNoise * axialFlow * 2.2 * env;
                    }
                }
                if (uPhase == 4) {
                    float intensity = (1.0 - uProgress) * smoothstep(0.0, 0.15, uProgress);
                    pulseColor += uColViolet * intensity * edge * 1.5;
                }
                float hoverFlow = 0.55 + 0.45 * sin(vUv.x * 40.0 - uTime * 10.0);
                vec3 hoverCol = mix(uColTeal, uColCyan, 0.4) + vec3(0.18);
                pulseColor += hoverCol * vHover * vHover * (0.8 + 0.6 * flowNoise) * hoverFlow * 1.7;
                gl_FragColor = vec4(baseColor + pulseColor, 1.0);
            }
        `,
    });

    const axonMaterial = branchMaterial.clone();
    Object.keys(uniforms).forEach((key) => {
        axonMaterial.uniforms[key] = (uniforms as any)[key];
    });
    axonMaterial.uniforms.uIsAxon = { value: 1 };

    const networkGroup = new THREE.Group();
    scene.add(networkGroup);

    networkGroup.add(new THREE.Mesh(new THREE.IcosahedronGeometry(CONFIG.somaRadius, 32), somaMaterial));
    networkGroup.add(new THREE.Mesh(new THREE.IcosahedronGeometry(CONFIG.somaRadius * 2.0, 16), haloMaterial));
    const coreMat = new THREE.MeshBasicMaterial({ color: CONFIG.colors.teal, transparent: true, opacity: 0.06, blending: THREE.AdditiveBlending, wireframe: true });
    networkGroup.add(new THREE.Mesh(new THREE.IcosahedronGeometry(CONFIG.somaRadius * 0.8, 3), coreMat));

    const synapsePositions: number[] = [];

    function buildBranch(startPt: THREE.Vector3, dir: THREE.Vector3, length: number, radius: number, level: number, maxLevels: number, isAxon: boolean) {
        const segments = 12;
        const points = [startPt.clone()];
        const cur = startPt.clone();
        const cDir = dir.clone();
        for (let i = 0; i < segments; i++) {
            const curl = new THREE.Vector3(Math.random() - 0.5, Math.random() - 0.5, Math.random() - 0.5).multiplyScalar(isAxon ? 0.3 : 0.8);
            cDir.add(curl).normalize();
            cur.add(cDir.clone().multiplyScalar(length / segments));
            points.push(cur.clone());
        }
        const curve = new THREE.CatmullRomCurve3(points);
        const tubeGeo = new THREE.TubeGeometry(curve, segments * 3, radius, 10, false);
        networkGroup.add(new THREE.Mesh(tubeGeo, isAxon ? axonMaterial : branchMaterial));

        if (level < maxLevels) {
            const childCount = isAxon ? (Math.random() > 0.3 ? 1 : 2) : (Math.random() > 0.2 ? 2 : 3);
            for (let j = 0; j < childCount; j++) {
                const splitDir = cDir.clone().add(new THREE.Vector3(Math.random() - 0.5, Math.random() - 0.5, Math.random() - 0.5).multiplyScalar(0.8)).normalize();
                buildBranch(cur, splitDir, length * (0.6 + Math.random() * 0.3), radius * 0.65, level + 1, maxLevels, isAxon);
            }
        } else {
            synapsePositions.push(cur.x, cur.y, cur.z);
        }
    }

    for (let i = 0; i < CONFIG.dendriteTrees; i++) {
        const dir = new THREE.Vector3(Math.random() - 0.5, Math.random() - 0.5, Math.random() - 0.5).normalize();
        if (dir.z > 0.3) dir.z -= 0.8;
        dir.normalize();
        buildBranch(dir.clone().multiplyScalar(CONFIG.somaRadius - 0.5), dir, 12 + Math.random() * 5, 0.4, 0, 2, false);
    }
    for (let i = 0; i < CONFIG.axonTrees; i++) {
        const dir = new THREE.Vector3((Math.random() - 0.5) * 0.5, (Math.random() - 0.5) * 0.5, 1.0).normalize();
        buildBranch(dir.clone().multiplyScalar(CONFIG.somaRadius - 0.5), dir, 25 + Math.random() * 10, 0.6, 0, 2, true);
    }

    const synGeo = new THREE.BufferGeometry();
    synGeo.setAttribute("position", new THREE.Float32BufferAttribute(synapsePositions, 3));
    const synSizes = new Float32Array(synapsePositions.length / 3);
    for (let i = 0; i < synSizes.length; i++) synSizes[i] = Math.random();
    synGeo.setAttribute("aSize", new THREE.BufferAttribute(synSizes, 1));

    const synMat = new THREE.ShaderMaterial({
        uniforms,
        transparent: true,
        blending: THREE.AdditiveBlending,
        depthWrite: false,
        vertexShader: `
            ${shaderNoise}
            ${shaderSway}
            attribute float aSize;
            uniform float uTime;
            uniform float uSomaRadius;
            uniform float uSway;
            varying float vSize;
            varying float vTwinkle;
            void main() {
                vSize = aSize;
                vTwinkle = 0.55 + 0.45 * sin(uTime * (1.5 + aSize * 2.0) + aSize * 30.0);
                vec3 pos = applySway(position, uTime, uSomaRadius, uSway);
                pos.y += sin(uTime * 2.0 + pos.x) * 0.5;
                vec4 mvPosition = modelViewMatrix * vec4(pos, 1.0);
                gl_PointSize = (18.0 + aSize * 16.0) * (1.0 + vTwinkle * 0.25) * (100.0 / -mvPosition.z);
                gl_Position = projectionMatrix * mvPosition;
            }
        `,
        fragmentShader: `
            uniform int uPhase;
            uniform float uProgress;
            uniform vec3 uColCyan;
            uniform vec3 uColTeal;
            uniform vec3 uColGold;
            uniform vec3 uColMagenta;
            varying float vSize;
            varying float vTwinkle;
            void main() {
                vec2 coord = gl_PointCoord - vec2(0.5);
                float dist = length(coord);
                if (dist > 0.5) discard;
                float core = exp(-dist * dist * 22.0);
                float halo = smoothstep(0.5, 0.0, dist);
                float alpha = (core + halo * 0.35) * vTwinkle;
                vec3 color = mix(uColCyan, uColTeal, vSize) * (0.45 + vTwinkle * 0.4);
                if (uPhase == 1 || uPhase == 3) {
                    float spark = step(0.8, fract(vSize * 10.0 + uProgress * 5.0));
                    color = mix(color, uColGold, spark * 2.0);
                } else if (uPhase == 4) {
                    color = mix(color, uColMagenta, (1.0 - uProgress));
                }
                gl_FragColor = vec4(color, alpha);
            }
        `,
    });
    networkGroup.add(new THREE.Points(synGeo, synMat));

    const dustCount = 1100;
    const dustPos = new Float32Array(dustCount * 3);
    const dustRand = new Float32Array(dustCount);
    for (let i = 0; i < dustCount; i++) {
        dustPos[i * 3] = (Math.random() - 0.5) * 160;
        dustPos[i * 3 + 1] = (Math.random() - 0.5) * 160;
        dustPos[i * 3 + 2] = (Math.random() - 0.5) * 160;
        dustRand[i] = Math.random();
    }
    const dustGeo = new THREE.BufferGeometry();
    dustGeo.setAttribute("position", new THREE.BufferAttribute(dustPos, 3));
    dustGeo.setAttribute("aRand", new THREE.BufferAttribute(dustRand, 1));
    const dustMat = new THREE.ShaderMaterial({
        uniforms,
        transparent: true,
        blending: THREE.AdditiveBlending,
        depthWrite: false,
        vertexShader: `
            attribute float aRand;
            uniform float uTime;
            varying float vRand;
            void main() {
                vRand = aRand;
                vec3 pos = position;
                pos.y += sin(uTime * 0.2 + aRand * 6.2831) * 1.6;
                pos.x += cos(uTime * 0.15 + aRand * 6.2831) * 1.2;
                vec4 mvPosition = modelViewMatrix * vec4(pos, 1.0);
                gl_PointSize = (1.4 + aRand * 2.6) * (150.0 / -mvPosition.z);
                gl_Position = projectionMatrix * mvPosition;
            }
        `,
        fragmentShader: `
            uniform vec3 uColCyan;
            uniform vec3 uColViolet;
            uniform vec3 uColTeal;
            varying float vRand;
            void main() {
                vec2 c = gl_PointCoord - vec2(0.5);
                float d = length(c);
                if (d > 0.5) discard;
                float a = smoothstep(0.5, 0.0, d);
                vec3 col = mix(uColTeal, uColViolet, vRand);
                col = mix(col, uColCyan, 0.3);
                gl_FragColor = vec4(col, a * (0.18 + vRand * 0.22));
            }
        `,
    });
    const dust = new THREE.Points(dustGeo, dustMat);
    scene.add(dust);

    function triggerImpulse() {
        if (STATE.isAnimating) return;
        STATE.isAnimating = true;
        STATE.phase = 1;
        STATE.progress = 0;
    }

    // The page's text sits above the canvas, so pointer events are read on the window and mapped into the canvas.
    const pointerTarget = new THREE.Vector2(10, 10);
    let pointerSeen = false;
    const inside = (e: PointerEvent) => {
        const r = canvas.getBoundingClientRect();
        return { r, ok: e.clientX >= r.left && e.clientX <= r.right && e.clientY >= r.top && e.clientY <= r.bottom };
    };
    const onMove = (e: PointerEvent) => {
        const { r, ok } = inside(e);
        if (!ok) { pointerTarget.set(10, 10); return; }
        pointerTarget.set(((e.clientX - r.left) / r.width) * 2 - 1, -(((e.clientY - r.top) / r.height) * 2 - 1));
        if (!pointerSeen) { uniforms.uMouse.value.copy(pointerTarget); pointerSeen = true; }
    };
    const onDown = (e: PointerEvent) => { if (inside(e).ok) triggerImpulse(); };
    const onLeave = () => pointerTarget.set(10, 10);
    window.addEventListener("pointermove", onMove);
    window.addEventListener("pointerdown", onDown);
    document.addEventListener("pointerleave", onLeave);

    const ro = new ResizeObserver(() => applyResponsiveScene());
    ro.observe(canvas);

    const clock = new THREE.Clock();
    let autoFireTimer = 5.0;
    let raf = 0;

    function animate() {
        raf = requestAnimationFrame(animate);
        const dt = Math.min(0.05, clock.getDelta());
        const time = clock.getElapsedTime();
        uniforms.uTime.value = time;
        gradePass.uniforms.uTime.value = time;
        uniforms.uMouse.value.lerp(pointerTarget, 1.0 - Math.exp(-dt * 8.0));
        controls.update();
        dust.rotation.y = time * 0.02;
        dust.rotation.x = Math.sin(time * 0.01) * 0.05;

        if (!STATE.isAnimating && !reduceMotion) {
            autoFireTimer -= dt;
            if (autoFireTimer <= 0.0) {
                triggerImpulse();
                autoFireTimer = 7.0 + Math.random() * 6.0;
            }
        }
        if (STATE.isAnimating) {
            const speed = [1.0, 0.7, 0.9, 0.8, 0.5][STATE.phase] ?? 1.0;
            STATE.progress += dt * speed;
            if (STATE.progress >= 1.0) {
                STATE.progress = 0.0;
                STATE.phase++;
                if (STATE.phase > 4) {
                    STATE.phase = 0;
                    STATE.isAnimating = false;
                }
            }
        }
        let bloomTarget = REST_BLOOM;
        if (STATE.isAnimating && STATE.phase === 2) bloomTarget = REST_BLOOM + 0.14 * Math.sin(STATE.progress * Math.PI);
        bloomPass.strength += (bloomTarget - bloomPass.strength) * (1.0 - Math.exp(-dt * 3.5));
        uniforms.uPhase.value = STATE.phase;
        uniforms.uProgress.value = STATE.progress;
        composer.render();
    }
    animate();

    return () => {
        cancelAnimationFrame(raf);
        ro.disconnect();
        window.removeEventListener("pointermove", onMove);
        window.removeEventListener("pointerdown", onDown);
        document.removeEventListener("pointerleave", onLeave);
        controls.dispose();
        scene.traverse((o: any) => {
            o.geometry?.dispose?.();
            if (o.material) (Array.isArray(o.material) ? o.material : [o.material]).forEach((m: THREE.Material) => m.dispose());
        });
        bloomPass.dispose();
        composer.dispose();
        renderer.dispose();
    };
}
