import { createRequire } from 'node:module';
// r160 loaders/renderer expect a window-like global for URL and animation callbacks.
globalThis.self = { requestAnimationFrame() { return 0; }, cancelAnimationFrame() {}, URL };
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

export const MODEL_EXTENSIONS = new Set(['.stl', '.obj', '.fbx', '.gltf', '.glb']);

/** Resolve dependencies from the task project, never from the global or builtin directory. */
export function projectRequire(workspace) {
    return createRequire(path.join(workspace, 'package.json'));
}

export function requireThree(workspace) {
    try {
        return projectRequire(workspace)('three');
    } catch (error) {
        throw new Error('任务项目缺少 three：请在工作目录经用户批准后安装固定版本 three；' + error.message);
    }
}

export function resolveWorkspace(workspace) {
    const root = fs.realpathSync(path.resolve(workspace));
    if (!fs.statSync(root).isDirectory()) throw new Error('工作空间不存在或不是目录');
    return root;
}

export function resolveInWorkspace(root, input, mustExist = true) {
    if (typeof input !== 'string' || input.includes('\0')) throw new Error('路径参数无效');
    const candidate = path.isAbsolute(input) ? input : path.join(root, input);
    let resolved = path.resolve(candidate);
    if (mustExist) {
        if (!fs.existsSync(resolved)) throw new Error('路径不存在：' + input);
        resolved = fs.realpathSync(resolved);
    } else {
        // Resolve every existing ancestor so a symlinked output directory cannot escape.
        const missing = [];
        let ancestor = resolved;
        while (!fs.existsSync(ancestor)) {
            missing.push(path.basename(ancestor));
            const parent = path.dirname(ancestor);
            if (parent === ancestor) break;
            ancestor = parent;
        }
        resolved = path.join(fs.realpathSync(ancestor), ...missing.reverse());
    }
    const relative = path.relative(root, resolved);
    if (relative.startsWith('..' + path.sep) || relative === '..' || path.isAbsolute(relative)) {
        throw new Error('拒绝访问工作空间之外的路径：' + input);
    }
    return resolved;
}

export function resolveInput(root, input) {
    const target = resolveInWorkspace(root, input);
    if (!fs.statSync(target).isFile()) throw new Error('输入不是文件：' + input);
    if (!MODEL_EXTENSIONS.has(path.extname(target).toLowerCase())) {
        throw new Error('不支持的模型格式，仅支持 STL/OBJ/FBX/glTF/GLB');
    }
    return target;
}

function decodeLocalResourceURL(root, url, base) {
    if (base) {
        if (/^[a-z][a-z\d+.-]*:/i.test(url) || url.startsWith('//')) {
            throw new Error('模型资源不允许远程地址或非相对 URL：' + url.slice(0, 160));
        }
        url = new URL(url, pathToFileURL(path.dirname(base) + path.sep)).pathname;
    }
    if (url.startsWith('file:')) {
        const parsed = new URL(url);
        if (parsed.username || parsed.password) throw new Error('模型资源 URL 不允许凭据');
        return resolveInWorkspace(root, fileURLToPath(parsed));
    }
    if (/^[a-z][a-z\d+.-]*:/i.test(url)) {
        throw new Error('模型资源不允许远程地址或非 file URL：' + url.slice(0, 160));
    }
    const decoded = decodeURIComponent(url);
    if (decoded.startsWith('//') || decoded.includes('\\')) throw new Error('模型资源路径无效：' + url.slice(0, 160));
    if (/^https?:/i.test(decoded) || /^\/\//.test(decoded)) throw new Error('模型资源不允许远程地址：' + url.slice(0, 160));
    return resolveInWorkspace(root, decoded);
}

function localResourceManager(THREE, root) {
    const manager = new THREE.LoadingManager();
    let canvas;
    async function decodeImage(source) {
        if (!canvas) canvas = projectRequire(root)('@napi-rs/canvas');
        const image = await canvas.loadImage(source);
        const surface = canvas.createCanvas(image.width, image.height);
        const context = surface.getContext('2d');
        context.drawImage(image, 0, 0);
        return { width: image.width, height: image.height, data: context.getImageData(0, 0, image.width, image.height).data };
    }
    let pendingBlobResolve;
    let nextBlobId = 0;
    const pendingBlob = new Promise((resolve, reject) => { pendingBlobResolve = { resolve, reject }; });
    // Blob URLs are scoped per manager; convert their bytes before native image decoding.
    const blobs = new Map();
    const resourceErrors = [];
    manager.itemError = url => resourceErrors.push(new Error('资源加载失败：' + url));
    const blobURL = {
        createObjectURL(blob) {
            const url = `blob:glados-local/${nextBlobId++}`;
            const pending = blob.arrayBuffer().then(bytes => `data:${blob.type || 'application/octet-stream'};base64,`
                + Buffer.from(bytes).toString('base64'));
            blobs.set(url, pending);
            pending.then(pendingBlobResolve.resolve, pendingBlobResolve.reject);
            return url;
        },
        revokeObjectURL() {},
    };
    self.URL = blobURL;
    manager.setURLModifier(url => {
        if (url.startsWith('data:')) return url;
        if (url.startsWith('blob:')) return url;
        return pathToFileURL(decodeLocalResourceURL(root, url)).href;
    });
    const embeddedLoader = Object.create({ isImageBitmapLoader: true });
    embeddedLoader.load = (url, onLoad, _onProgress, onError) => {
        manager.itemStart(url);
        const pending = url.startsWith('data:') ? Promise.resolve(url)
            : blobs.get(url) || Promise.reject(new Error('找不到本地嵌入资源：' + url));
        const promise = pending.then(async dataURL => {
            // GLTFLoader needs the source promise and callback, matching ImageBitmapLoader.
            const image = await decodeImage(dataURL);
            onLoad(image);
            manager.itemEnd(url);
            return image;
        }).catch(error => {
            resourceErrors.push(error);
            onError(new Error('嵌入纹理解码失败：' + error.message));
            manager.itemEnd(url);
        });
        return promise;
    };
    manager.addHandler(/^(?:blob:|data:)/, embeddedLoader);
    manager.addHandler(/^(?!blob:|data:)/, {
        isImageBitmapLoader: true,
        load(url, onLoad, _onProgress, onError) {
            manager.itemStart(url);
            try {
                const target = decodeLocalResourceURL(root, url);
                const promise = decodeImage(target).then(image => {
                    onLoad(image);
                    return image;
                });
                promise.catch(error => onError(new Error('纹理解码失败：' + target + '；' + error.message)))
                    .finally(() => manager.itemEnd(url));
                return promise;
            } catch (error) {
                resourceErrors.push(error);
                onError(new Error('纹理读取失败：' + error.message));
                manager.itemEnd(url);
                return Promise.reject(error);
            }
        },
    });
    manager.resourceErrors = resourceErrors;
    return { manager, embeddedLoader };
}

export async function loadModel(root, input) {
    const target = resolveInput(root, input);
    const THREE = requireThree(root);
    const extension = path.extname(target).toLowerCase();
    const bytes = fs.readFileSync(target);
    const text = bytes.toString('utf8');
    let object;
    if (extension === '.stl') {
        const { STLLoader } = projectRequire(root)('three/addons/loaders/STLLoader.js');
        const { mergeVertices } = projectRequire(root)('three/addons/utils/BufferGeometryUtils.js');
        const geometry = new STLLoader().parse(bytes.buffer.slice(
            bytes.byteOffset, bytes.byteOffset + bytes.byteLength));
        // Weld positional duplicates for topology checks; smooth normals must follow welding.
        for (const name of Object.keys(geometry.attributes)) {
            if (name !== 'position') geometry.deleteAttribute(name);
        }
        const welded = mergeVertices(geometry, 1e-5);
        geometry.dispose();
        welded.computeVertexNormals();
        object = new THREE.Mesh(welded, new THREE.MeshStandardMaterial({
            color: 0xd3a36f, roughness: 0.65, metalness: 0.1,
        }));
    } else if (extension === '.obj') {
        const { OBJLoader } = projectRequire(root)('three/addons/loaders/OBJLoader.js');
        object = new OBJLoader().parse(text);
        const { mergeVertices } = projectRequire(root)('three/addons/utils/BufferGeometryUtils.js');
        object.traverse(child => {
            if (child.isMesh && child.geometry && !child.geometry.getIndex()) {
                const previous = child.geometry;
                child.geometry = mergeVertices(child.geometry);
                child.geometry.computeVertexNormals();
                previous.dispose();
            }
        });
    } else if (extension === '.fbx') {
        const { FBXLoader } = projectRequire(root)('three/addons/loaders/FBXLoader.js');
        const { manager } = localResourceManager(THREE, root);
        const loader = new FBXLoader(manager);
        object = loader.parse(bytes.buffer.slice(
            bytes.byteOffset, bytes.byteOffset + bytes.byteLength), path.dirname(target) + path.sep);
        await new Promise((resolve, reject) => {
            let timer;
            manager.onLoad = () => {
                clearTimeout(timer);
                pendingBlob.then(resolve, reject);
            };
            manager.onError = url => {
                clearTimeout(timer);
                reject(new Error('FBX 资源加载失败：' + url));
            };
            // Without resources Three.js does not notify LoadingManager; blob decoding still must settle.
            timer = setTimeout(() => pendingBlob.then(resolve, reject), 0);
        });
    } else {
        const { GLTFLoader } = projectRequire(root)('three/addons/loaders/GLTFLoader.js');
        let json;
        if (extension === '.gltf') {
            json = JSON.parse(text);
            for (const buffer of json.buffers || []) {
                if (buffer.uri?.startsWith('data:')) {
                    throw new Error('glTF 内嵌 buffer 请转为 GLB 或工作空间内独立 .bin；不以 fetch 加载');
                }
                if (buffer.uri) {
                    const bufferPath = decodeLocalResourceURL(root, buffer.uri, target);
                    if (fs.statSync(bufferPath).size < buffer.byteLength) throw new Error('glTF buffer 长度不足：' + buffer.uri);
                }
            }
            for (const image of json.images || []) {
                if (image.uri && !image.uri.startsWith('data:')) {
                    decodeLocalResourceURL(root, image.uri, target);
                }
            }
        }
        const { manager, embeddedLoader } = localResourceManager(THREE, root);
        object = (await new GLTFLoader(manager).register(parser => {
            // Node fetch does not implement file URLs; buffers must use the same local sandbox.
            parser.fileLoader.load = (url, onLoad, _onProgress, onError) => {
                try {
                    const bufferPath = decodeLocalResourceURL(root, url);
                    const buffer = fs.readFileSync(bufferPath);
                    Promise.resolve().then(() => onLoad(buffer.buffer.slice(
                        buffer.byteOffset, buffer.byteOffset + buffer.byteLength)));
                } catch (error) {
                    manager.resourceErrors.push(error);
                    onError(error);
                }
            };
            const original = parser.loadImageSource;
            parser.loadImageSource = function(index, loader) {
                return original.call(this, index, loader).catch(error => {
                    manager.resourceErrors.push(error);
                    throw error;
                });
            };
            parser.textureLoader = embeddedLoader;
            json = parser.json;
            return { name: 'LocalResourceMetadata' };
        }).parseAsync(
            extension === '.glb'
                ? bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength)
                : text,
            path.dirname(target) + path.sep)).scene;
        if (manager.resourceErrors.length) {
            throw new Error('glTF 资源加载失败：' + manager.resourceErrors.map(error => error.message).join('；'));
        }
        if (json?.images?.length) {
            const loadedTextures = [];
            object.traverse(child => {
                if (child.isMesh) for (const material of Array.isArray(child.material) ? child.material : [child.material]) {
                    for (const value of Object.values(material)) if (value?.isTexture) loadedTextures.push(value);
                }
            });
            if (!loadedTextures.length) throw new Error('glTF 纹理加载失败：未加载到纹理');
        }
    }
    if (!object) throw new Error('模型解析结果为空');
    return { THREE, object, target };
}

export function eachMesh(object, callback) {
    object.traverse(child => {
        if (child.isMesh && child.geometry) callback(child);
    });
}

export function validateOutput(root, output) {
    const target = resolveInWorkspace(root, output, false);
    const parent = resolveInWorkspace(root, path.dirname(target));
    if (!fs.statSync(parent).isDirectory()) throw new Error('输出父路径不是目录');
    if (fs.existsSync(target)) {
        const actual = fs.realpathSync(target);
        if (!fs.statSync(actual).isFile()) throw new Error('输出路径不是文件');
    }
    return target;
}

export function parseArguments(argv, allowedOptions = []) {
    const allowed = new Set(allowedOptions);
    const result = { _: [] };
    for (let index = 0; index < argv.length; index++) {
        const token = argv[index];
        if (!token.startsWith('--')) {
            throw new Error('不接受位置参数：' + token);
        }
        const name = token.slice(2);
        if (!allowed.has(name)) throw new Error('不支持的参数：' + token);
        if (argv[index + 1] === undefined || argv[index + 1].startsWith('--')) {
            throw new Error('缺少参数值：' + token);
        }
        result[name] = argv[++index];
    }
    if (result.workspace === undefined) throw new Error('缺少必需参数 --workspace');
    if (result.input === undefined) throw new Error('缺少必需参数 --input');
    return result;
}

export function positiveNumber(value, fallback, name) {
    if (value === undefined) return fallback;
    const number = Number(value);
    if (!Number.isFinite(number) || number <= 0) throw new Error(name + ' 必须是正数');
    return number;
}
