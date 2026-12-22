#include "realesrgan_engine.h"

#include <algorithm>
#include <chrono>
#include <mutex>
#include <vector>
#include "gpu.h"
#include "mat.h"

namespace {
std::once_flag gGpuInitOnce;

void ensureGpuInitialized() {
    std::call_once(gGpuInitOnce, []() {
        ncnn::create_gpu_instance();
    });
}
} // namespace

RealEsrganEngine::~RealEsrganEngine() {
    unload();
}

void RealEsrganEngine::unload() {
    if (net_) {
        net_->clear();
        net_.reset();
    }
    loaded_ = false;
    usingVulkan_ = false;
}

bool RealEsrganEngine::isVulkanAvailable() {
    ensureGpuInitialized();
    return ncnn::get_gpu_count() > 0;
}

std::string RealEsrganEngine::getGpuName() {
    ensureGpuInitialized();
    if (ncnn::get_gpu_count() <= 0) {
        return "CPU Only";
    }
    return ncnn::get_gpu_info(0).device_name();
}

std::string RealEsrganEngine::runSingleTileDiagnostic(
    const std::string& paramPath,
    const std::string& binPath,
    int tileSize,
    bool useFp16
) {
    ensureGpuInitialized();
    const int gpuCount = ncnn::get_gpu_count();
    if (gpuCount <= 0) {
        return "GAGAL (get_gpu_count=" + std::to_string(gpuCount) + ")";
    }

    ncnn::Net net;
    net.opt.use_vulkan_compute = true;
    net.opt.use_fp16_packed = useFp16;
    net.opt.use_fp16_storage = useFp16;
    net.opt.use_fp16_arithmetic = useFp16;
    net.opt.use_int8_storage = false;
    net.opt.use_subgroup_vote = false;
    net.set_vulkan_device(0);

    const int pRet = net.load_param(paramPath.c_str());
    if (pRet != 0) {
        return "GAGAL (load_param ret=" + std::to_string(pRet) + ")";
    }
    const int mRet = net.load_model(binPath.c_str());
    if (mRet != 0) {
        return "GAGAL (load_model ret=" + std::to_string(mRet) + ")";
    }

    const auto& inIndexes = net.input_indexes();
    const auto& outIndexes = net.output_indexes();
    if (inIndexes.empty() || outIndexes.empty()) {
        return "GAGAL (no input/output blobs)";
    }

    std::vector<uint8_t> dummyRgba(static_cast<size_t>(tileSize) * tileSize * 4, 128);
    ncnn::Mat in = ncnn::Mat::from_pixels(dummyRgba.data(), ncnn::Mat::PIXEL_RGBA2RGB, tileSize, tileSize);
    const float normVals[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
    in.substract_mean_normalize(nullptr, normVals);

    const auto t0 = std::chrono::steady_clock::now();
    ncnn::Mat out;
    ncnn::Extractor ex = net.create_extractor();
    const int inRet = ex.input(inIndexes[0], in);
    const int outRet = (inRet == 0) ? ex.extract(outIndexes[0], out) : inRet;
    const auto t1 = std::chrono::steady_clock::now();
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();

    if (outRet != 0 || out.empty()) {
        return "GAGAL (inRet=" + std::to_string(inRet) +
               ", outRet=" + std::to_string(outRet) +
               ", empty=" + std::to_string(out.empty() ? 1 : 0) +
               ", " + std::to_string(ms) + " ms)";
    }
    return "OK (" + std::to_string(ms) + " ms, out=" +
           std::to_string(out.w) + "x" + std::to_string(out.h) + ")";
}

bool RealEsrganEngine::loadModel(
    const std::string& paramPath,
    const std::string& binPath,
    int modelScale,
    bool useVulkan,
    std::string& errorOut
) {
    unload();
    ensureGpuInitialized();

    auto tryLoad = [&](bool enableVulkan, std::string& err) -> std::unique_ptr<ncnn::Net> {
        auto net = std::make_unique<ncnn::Net>();
        const bool vulkanReady = enableVulkan && ncnn::get_gpu_count() > 0;
        net->opt.use_vulkan_compute = vulkanReady;
        // Disable fp16/subgroup optimizations to avoid Adreno Vulkan driver crashes
        net->opt.use_fp16_packed = false;
        net->opt.use_fp16_storage = false;
        net->opt.use_fp16_arithmetic = false;
        net->opt.use_int8_storage = false;
        net->opt.use_subgroup_vote = false;
        net->opt.num_threads = 4;

        if (vulkanReady) {
            net->set_vulkan_device(0);
        }

        const int pRet = net->load_param(paramPath.c_str());
        if (pRet != 0) {
            err = (vulkanReady ? "Vulkan" : "CPU") + std::string(" load_param ret=") + std::to_string(pRet);
            return nullptr;
        }
        const int mRet = net->load_model(binPath.c_str());
        if (mRet != 0) {
            err = (vulkanReady ? "Vulkan" : "CPU") + std::string(" load_model ret=") + std::to_string(mRet);
            return nullptr;
        }
        return net;
    };

    std::string err;
    const int gpuCount = ncnn::get_gpu_count();
    bool actualVulkan = useVulkan && gpuCount > 0;
    if (useVulkan && gpuCount <= 0) {
        vulkanFallbackReason_ = "ncnn::get_gpu_count() == " + std::to_string(gpuCount);
    }
    auto net = tryLoad(actualVulkan, err);
    if (!net && actualVulkan) {
        vulkanFallbackReason_ = err;
        // Fallback to CPU if Vulkan model upload fails
        actualVulkan = false;
        net = tryLoad(false, err);
    } else if (net && actualVulkan) {
        vulkanFallbackReason_.clear();
    }
    if (!net) {
        errorOut = err;
        return false;
    }

    const auto& inIndexes = net->input_indexes();
    const auto& outIndexes = net->output_indexes();
    if (inIndexes.empty() || outIndexes.empty()) {
        errorOut = "Model has no input or output blobs";
        return false;
    }

    inputIndex_ = inIndexes[0];
    outputIndex_ = outIndexes[0];
    modelScale_ = modelScale;
    usingVulkan_ = actualVulkan;
    net_ = std::move(net);
    loaded_ = true;
    return true;
}

bool RealEsrganEngine::upscaleRgba(
    const uint8_t* srcRgba,
    int srcWidth,
    int srcHeight,
    int srcStrideBytes,
    uint8_t* dstRgba,
    int dstStrideBytes,
    int tileSize,
    int tilePad,
    const std::atomic<bool>& cancelFlag,
    const std::function<void(int, int)>& onProgress,
    std::string& errorOut
) {
    if (!loaded_ || !net_) {
        errorOut = "Model is not loaded";
        return false;
    }
    if (srcWidth <= 0 || srcHeight <= 0) {
        errorOut = "Invalid source dimensions";
        return false;
    }

    const int effectiveTileSize = std::max(64, tileSize);
    const int effectivePad = std::max(4, tilePad);
    const int tilesX = (srcWidth + effectiveTileSize - 1) / effectiveTileSize;
    const int tilesY = (srcHeight + effectiveTileSize - 1) / effectiveTileSize;
    const int totalTiles = tilesX * tilesY;
    int completedTiles = 0;

    const float normVals[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
    const float denormVals[3] = {255.0f, 255.0f, 255.0f};

    std::vector<uint8_t> tileInputRgba;
    std::vector<uint8_t> tileOutputRgba;

    for (int ty = 0; ty < tilesY; ++ty) {
        for (int tx = 0; tx < tilesX; ++tx) {
            if (cancelFlag.load(std::memory_order_relaxed)) {
                errorOut = "Cancelled";
                return false;
            }

            const int x0 = tx * effectiveTileSize;
            const int y0 = ty * effectiveTileSize;
            const int x1 = std::min(x0 + effectiveTileSize, srcWidth);
            const int y1 = std::min(y0 + effectiveTileSize, srcHeight);

            const int px0 = std::max(0, x0 - effectivePad);
            const int py0 = std::max(0, y0 - effectivePad);
            const int px1 = std::min(srcWidth, x1 + effectivePad);
            const int py1 = std::min(srcHeight, y1 + effectivePad);

            const int pw = px1 - px0;
            const int ph = py1 - py0;

            tileInputRgba.resize(static_cast<size_t>(pw) * ph * 4);
            for (int row = 0; row < ph; ++row) {
                const uint8_t* srcRow = srcRgba + static_cast<size_t>(py0 + row) * srcStrideBytes + px0 * 4;
                uint8_t* dstRow = tileInputRgba.data() + static_cast<size_t>(row) * pw * 4;
                std::copy_n(srcRow, pw * 4, dstRow);
            }

            ncnn::Mat in = ncnn::Mat::from_pixels(
                tileInputRgba.data(),
                ncnn::Mat::PIXEL_RGBA2RGB,
                pw,
                ph
            );
            in.substract_mean_normalize(nullptr, normVals);

            ncnn::Mat out;
            {
                ncnn::Extractor ex = net_->create_extractor();
                const int inRet = ex.input(inputIndex_, in);
                const int outRet = (inRet == 0) ? ex.extract(outputIndex_, out) : inRet;
                if (outRet != 0 || out.empty()) {
                    errorOut = std::string(usingVulkan_ ? "Vulkan" : "CPU") +
                               " inference failed (inRet=" + std::to_string(inRet) +
                               ", outRet=" + std::to_string(outRet) +
                               ", empty=" + std::to_string(out.empty() ? 1 : 0) +
                               ", tile=" + std::to_string(pw) + "x" + std::to_string(ph) + ")";
                    return false;
                }
            }

            out.substract_mean_normalize(nullptr, denormVals);

            const int outW = out.w;
            const int outH = out.h;
            tileOutputRgba.resize(static_cast<size_t>(outW) * outH * 4);
            out.to_pixels(tileOutputRgba.data(), ncnn::Mat::PIXEL_RGB2RGBA);

            const int cropX = (x0 - px0) * modelScale_;
            const int cropY = (y0 - py0) * modelScale_;
            const int cropW = (x1 - x0) * modelScale_;
            const int cropH = (y1 - y0) * modelScale_;

            for (int row = 0; row < cropH; ++row) {
                const int srcTileY = cropY + row;
                if (srcTileY >= outH) break;
                const uint8_t* tileRow = tileOutputRgba.data() +
                    (static_cast<size_t>(srcTileY) * outW + cropX) * 4;
                uint8_t* dstRow = dstRgba +
                    static_cast<size_t>(y0 * modelScale_ + row) * dstStrideBytes +
                    static_cast<size_t>(x0 * modelScale_) * 4;
                const int copyW = std::min(cropW, outW - cropX);
                std::copy_n(tileRow, copyW * 4, dstRow);
            }

            ++completedTiles;
            if (onProgress) {
                onProgress(completedTiles, totalTiles);
            }
        }
    }

    return true;
}
