#!/usr/bin/env node
/** Read-only mesh inspection using the task project's Three.js installation. */
import { eachMesh, loadModel, parseArguments, positiveNumber, resolveWorkspace } from './three_runtime.mjs';

function finiteGeometry(mesh) {
    const position = mesh.geometry.getAttribute('position');
    return position && position.count > 0 && Array.from(position.array).every(Number.isFinite);
}

export function inspectMesh(THREE, object, maxFaces, maxDimension) {
    object.updateMatrixWorld(true);
    const issues = [];
    let meshCount = 0;
    let totalFaces = 0;
    const bounds = new THREE.Box3();
    let hasBounds = false;
    eachMesh(object, mesh => {
        meshCount++;
        if (!finiteGeometry(mesh)) { issues.push(`${mesh.name || '(未命名)'}: 顶点为空或含非有限值`); return; }
        const geometry = mesh.geometry;
        const position = geometry.getAttribute('position');
        const index = geometry.getIndex();
        const triangleCount = Math.floor((index ? index.count : position.count) / 3);
        if ((index ? index.count : position.count) % 3 !== 0) {
            issues.push(`${mesh.name || '(未命名)'}: 顶点/索引数不是 3 的整数倍，存在不完整三角面`);
        }
        if (index && Array.from(index.array).some(id => !Number.isInteger(id) || id < 0 || id >= position.count)) {
            issues.push(`${mesh.name || '(未命名)'}: 索引超出顶点范围`);
            return;
        }
        totalFaces += triangleCount;
        const edgeUse = new Map();
        const signedVolumeScale = new THREE.Matrix3().setFromMatrix4(mesh.matrixWorld).determinant();
        let positiveNormals = 0;
        let negativeNormals = 0;
        let signedVolume = 0;
        let signedArea = 0;
        const a = new THREE.Vector3();
        const b = new THREE.Vector3();
        const c = new THREE.Vector3();
        const normal = new THREE.Vector3();
        const cross = new THREE.Vector3();
        for (let triangle = 0; triangle < triangleCount; triangle++) {
            const offset = triangle * 3;
            const ids = [0, 1, 2].map(step => index ? index.getX(offset + step) : offset + step);
            a.fromBufferAttribute(position, ids[0]).applyMatrix4(mesh.matrixWorld);
            b.fromBufferAttribute(position, ids[1]).applyMatrix4(mesh.matrixWorld);
            c.fromBufferAttribute(position, ids[2]).applyMatrix4(mesh.matrixWorld);
            normal.subVectors(b, a).cross(new THREE.Vector3().subVectors(c, a));
            signedVolume += a.dot(cross.crossVectors(b, c)) / 6;
            signedArea += normal.dot(a.clone().add(b).add(c).divideScalar(3)) / 6;
            if (geometry.getAttribute('normal')) {
                const storedNormal = new THREE.Vector3().fromBufferAttribute(geometry.getAttribute('normal'), ids[0]);
                storedNormal.add(new THREE.Vector3().fromBufferAttribute(geometry.getAttribute('normal'), ids[1]));
                storedNormal.add(new THREE.Vector3().fromBufferAttribute(geometry.getAttribute('normal'), ids[2])).normalize();
                const dot = normal.dot(storedNormal);
                if (dot > 1e-8) positiveNormals++;
                else if (dot < -1e-8) negativeNormals++;
            }
            for (let edge = 0; edge < 3; edge++) {
                const first = ids[edge];
                const second = ids[(edge + 1) % 3];
                const key = first < second ? `${first}:${second}` : `${second}:${first}`;
                edgeUse.set(key, (edgeUse.get(key) || 0) + 1);
            }
        }
        const nonManifold = [...edgeUse.values()].filter(count => count !== 2).length;
        if (nonManifold) issues.push(`${mesh.name || '(未命名)'}: ${nonManifold} 条非流形边（含开放边界）`);
        const inward = signedVolumeScale >= 0 ? signedVolume < -1e-8 || signedArea < -1e-8
            : signedVolume > 1e-8 || signedArea > 1e-8;
        if (inward) issues.push(`${mesh.name || '(未命名)'}: 封闭网格整体法线疑似朝内（启发式）`);
        if (positiveNormals && negativeNormals) {
            issues.push(`${mesh.name || '(未命名)'}: 几何绕序与存储法线方向不一致（${negativeNormals}/${triangleCount} 个面相反）`);
        }
        const meshBounds = new THREE.Box3().setFromObject(mesh);
        if (!meshBounds.isEmpty()) {
            bounds.union(meshBounds);
            hasBounds = true;
        }
    });
    if (!meshCount || !totalFaces) issues.push('文件中没有非空三角网格');
    if (totalFaces > maxFaces) issues.push(`总面数 ${totalFaces} 超过预算 ${maxFaces}`);
    const size = new THREE.Vector3();
    if (hasBounds) bounds.getSize(size);
    if (maxDimension > 0 && Math.max(size.x, size.y, size.z) > maxDimension) {
        issues.push(`最大尺寸超过预算 ${maxDimension}`);
    }
    return {
        ok: issues.length === 0,
        meshCount,
        totalFaces,
        maxFaces,
        dimensions: hasBounds ? [size.x, size.y, size.z] : [0, 0, 0],
        issues,
    };
}

async function main() {
    const args = parseArguments(process.argv.slice(2), ['workspace', 'input', 'max-faces', 'max-dimension']);
    const root = resolveWorkspace(args.workspace);
    const maxFaces = positiveNumber(args['max-faces'], 300000, '--max-faces');
    const maxDimension = args['max-dimension'] === undefined ? 0
        : positiveNumber(args['max-dimension'], 0, '--max-dimension');
    const { THREE, object, target } = await loadModel(root, args.input);
    const report = { file: target, ...inspectMesh(THREE, object, maxFaces, maxDimension) };
    process.stdout.write(JSON.stringify(report, null, 2) + '\n');
    if (!report.ok) process.exitCode = 2;
}

try { await main(); }
catch (error) {
    process.stdout.write(JSON.stringify({ ok: false, error: error.message }, null, 2) + '\n');
    process.exitCode = 2;
}
