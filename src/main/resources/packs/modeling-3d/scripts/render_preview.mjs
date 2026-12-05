#!/usr/bin/env node
/** Render workspace models with Three.js WebGLRenderer and local headless WebGL. */
import fs from 'node:fs';
import path from 'node:path';
import { eachMesh, loadModel, parseArguments, positiveNumber, projectRequire, resolveInWorkspace, resolveWorkspace, validateOutput } from './three_runtime.mjs';

function createPreviewRenderer(THREE, width, height, workspace) {
    let createCanvas;
    let headlessGL;
    try {
        ({ createCanvas } = projectRequire(workspace)('@napi-rs/canvas'));
        headlessGL = projectRequire(workspace)('gl');
    } catch (error) {
        throw new Error('任务项目缺少预览依赖 @napi-rs/canvas 或 gl：' + error.message);
    }
    const context = headlessGL(width, height, {
        antialias: true, alpha: false, depth: true, stencil: true, preserveDrawingBuffer: true,
    });
    if (!context) throw new Error('本地无头 WebGL 后端初始化失败，无法生成真实预览');
    context.canvas = { width, height, style: {}, addEventListener() {}, removeEventListener() {} };
    context.getContextAttributes = () => ({ alpha: false, antialias: true, depth: true, stencil: true });
    const renderer = new THREE.WebGLRenderer({ canvas: context.canvas, context, antialias: true });
    renderer.setSize(width, height, false);
    renderer.setPixelRatio(1);
    renderer.outputColorSpace = THREE.SRGBColorSpace;
    return { renderer, createCanvas, context };
}

async function render(root, args) {
    const { THREE, object, target } = await loadModel(root, args.input);
    function finiteMaterial(material) {
        if (material.isMeshNormalMaterial) return false;
        for (const value of Object.values(material)) {
            if (value?.isTexture) {
                if (!value.image || !(value.image.width > 0) || !(value.image.height > 0)) return false;
            }
        }
        return true;
    }
    const width = positiveNumber(args.width, 1024, '--width');
    const height = positiveNumber(args.height, 1024, '--height');
    if (!Number.isInteger(width) || !Number.isInteger(height) || width > 4096 || height > 4096 || width < 64 || height < 64) {
        throw new Error('预览宽高必须是 64 至 4096 的整数');
    }
    const angles = (args.angles || '30,150,270').split(',').map(Number);
    if (angles.length < 3 || angles.some(angle => !Number.isFinite(angle))
            || new Set(angles.map(angle => ((angle % 360) + 360) % 360)).size < 3) {
        throw new Error('至少需要三个互不相同的方位角，用英文逗号分隔');
    }
    const elevation = args.elevation === undefined ? 25 : Number(args.elevation);
    if (!Number.isFinite(elevation) || Math.abs(elevation) > 85) throw new Error('仰角必须在 -85 到 85 度之间');
    const outputDir = resolveInWorkspace(root, args['output-dir'] || 'previews', false);
    if (outputDir === root) throw new Error('输出目录不能是工作空间根目录');
    fs.mkdirSync(outputDir, { recursive: true });
    if (fs.realpathSync(outputDir) !== resolveInWorkspace(root, outputDir)) throw new Error('输出目录越界');
    const scene = new THREE.Scene();
    scene.background = new THREE.Color(0x202632);
    scene.add(object);
    const bounds = new THREE.Box3();
    eachMesh(object, mesh => {
        const positions = mesh.geometry.getAttribute('position');
        if (!positions || !positions.count || !Array.from(positions.array).every(Number.isFinite)) {
            throw new Error('网格顶点为空或含非有限值：' + (mesh.name || '(未命名)'));
        }
        const materials = Array.isArray(mesh.material) ? mesh.material : [mesh.material];
        if (materials.some(material => material && !finiteMaterial(material))) {
            throw new Error('模型材质或纹理缺失、解码失败：' + (mesh.name || '(未命名)'));
        }
        if (!mesh.material) mesh.material = new THREE.MeshStandardMaterial({ color: 0xd3a36f, roughness: 0.65, metalness: 0.1 });
        bounds.union(new THREE.Box3().setFromObject(mesh));
    });
    if (bounds.isEmpty()) throw new Error('场景中没有可渲染网格');
    const center = bounds.getCenter(new THREE.Vector3());
    const radius = bounds.getSize(new THREE.Vector3()).length() / 2;
    if (!Number.isFinite(radius) || radius <= 0) throw new Error('模型包围盒无效');
    const camera = new THREE.PerspectiveCamera(40, width / height, Math.max(radius / 1000, 0.001), Math.max(radius * 20, 100));
    scene.add(new THREE.AmbientLight(0xffffff, 1.5));
    const light = new THREE.DirectionalLight(0xffffff, 3);
    light.position.copy(center).add(new THREE.Vector3(radius * 2, -radius * 2, radius * 3));
    light.target.position.copy(center);
    scene.add(light, light.target);
    const { renderer, createCanvas, context } = createPreviewRenderer(THREE, width, height, root);
    const pixels = new Uint8Array(width * height * 4);
    const images = [];
    try {
        for (const angle of angles) {
            const azimuth = angle * Math.PI / 180;
            const elevationRadians = elevation * Math.PI / 180;
            camera.position.copy(center).add(new THREE.Vector3(
                radius * 2.8 * Math.cos(elevationRadians) * Math.cos(azimuth),
                radius * 2.8 * Math.cos(elevationRadians) * Math.sin(azimuth),
                radius * 2.8 * Math.sin(elevationRadians)));
            camera.lookAt(center);
            renderer.render(scene, camera);
            context.readPixels(0, 0, width, height, context.RGBA, context.UNSIGNED_BYTE, pixels);
            const uniqueColors = new Set();
            for (let index = 0; index < pixels.length; index += 4) {
                uniqueColors.add(`${pixels[index]},${pixels[index + 1]},${pixels[index + 2]}`);
                if (uniqueColors.size > 1) break;
            }
            if (uniqueColors.size < 2) throw new Error('渲染结果为空或纯色，不作为有效预览');
            const outputCanvas = createCanvas(width, height);
            const outputContext = outputCanvas.getContext('2d');
            const image = outputContext.createImageData(width, height);
            // GL readback has its origin at bottom-left; PNG rows start at the top.
            for (let y = 0; y < height; y++) {
                image.data.set(pixels.subarray((height - y - 1) * width * 4, (height - y) * width * 4), y * width * 4);
            }
            outputContext.putImageData(image, 0, 0);
            const filename = `preview-${String(images.length + 1).padStart(2, '0')}-angle-${String(angle).replace(/[^0-9.-]/g, '_')}.png`;
            const output = validateOutput(root, path.join(outputDir, filename));
            fs.writeFileSync(output, outputCanvas.encodeSync('png'));
            if (!fs.statSync(output).size) throw new Error('预览图片为空');
            images.push({ path: output, angle, elevation });
        }
    } finally {
        renderer.dispose();
        if (context.getExtension('STACKGL_destroy_context')) context.getExtension('STACKGL_destroy_context').destroy();
    }
    const report = { ok: true, input: target, workspace: root, backend: 'three.js + gl + @napi-rs/canvas', width, height, images };
    const reportPath = validateOutput(root, path.join(outputDir, 'preview-report.json'));
    fs.writeFileSync(reportPath, JSON.stringify(report, null, 2) + '\n');
    process.stdout.write(JSON.stringify(report, null, 2) + '\n');
}

try {
    const args = parseArguments(process.argv.slice(2), [
        'workspace', 'input', 'output-dir', 'width', 'height', 'angles', 'elevation',
    ]);
    await render(resolveWorkspace(args.workspace), args);
} catch (error) {
    process.stdout.write(JSON.stringify({ ok: false, error: error.message }, null, 2) + '\n');
    process.exitCode = 2;
}
