let runtime;
let activeGenerator;

self.addEventListener('message', event => {
  const request = event.data;
  predict(request).catch(error => {
    self.postMessage({id: request.id, error: error.message});
  });
});

async function predict(request) {
  const instance = await loadRuntime();
  const generator = `${request.version}:${request.seed}:${request.dimension}:${request.flags}`;
  if (generator !== activeGenerator) {
    let result = instance.exports.cfxWebInit(
      request.version,
      BigInt(request.seed),
      request.dimension,
      request.flags
    );
    // Prebuilt WASM binaries predating MC_26_4 (36) return CFX_WEB_BAD_ARGS (3); fall back to
    // MC_26_3 (35) until buildWebPredictor refreshes predictor.wasm.
    if (result === 3 && request.version === 36) {
      result = instance.exports.cfxWebInit(
        35,
        BigInt(request.seed),
        request.dimension,
        request.flags
      );
    }
    if (result !== 0) throw new Error(`predictor initialization failed: ${result}`);
    activeGenerator = generator;
  }
  const result = instance.exports.cfxWebGenerateTile(
    request.blockX,
    request.blockZ,
    request.lod,
    request.exact ? 1 : 0
  );
  if (result !== 0) throw new Error(`terrain prediction failed: ${result}`);
  const cells = 258 * 258;
  const biomes = copyInt32(instance, instance.exports.cfxWebBiomeData(), cells);
  const heights = copyInt32(instance, instance.exports.cfxWebHeightData(), cells);
  const surfaces = copyInt32(instance, instance.exports.cfxWebSurfaceData(), cells);
  const canopies = copyInt32(instance, instance.exports.cfxWebCanopyData(), cells);
  self.postMessage({
    id: request.id,
    biomes: biomes.buffer,
    heights: heights.buffer,
    surfaces: surfaces.buffer,
    canopies: canopies.buffer,
    subBiomes: new ArrayBuffer(0),
    subSurfaces: new ArrayBuffer(0),
    subCanopies: new ArrayBuffer(0)
  }, [biomes.buffer, heights.buffer, surfaces.buffer, canopies.buffer]);
}

function copyInt32(instance, address, length) {
  const copy = new Int32Array(length);
  copy.set(new Int32Array(instance.exports.memory.buffer, address, length));
  return copy;
}

function loadRuntime() {
  if (!runtime) {
    const success = () => 0;
    const imports = {
      wasi_snapshot_preview1: {
        args_get: success,
        args_sizes_get: success,
        fd_close: success,
        fd_fdstat_get: success,
        fd_seek: success,
        fd_write: success,
        proc_exit: code => { throw new Error(`predictor exited: ${code}`); }
      }
    };
    runtime = WebAssembly.instantiateStreaming(fetch('/predictor.wasm'), imports)
      .then(result => result.instance);
  }
  return runtime;
}
