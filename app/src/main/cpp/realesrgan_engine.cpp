#include "realesrgan_engine.h"

#include <algorithm>
#include <cmath>
#include <vector>
#include "gpu.h"
#include "mat.h"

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
    return ncnn::get_gpu_count() > 0;
}

std::string RealEsrganEngine::getGpuName() {
    if (ncnn::get_gpu_count() <= 0) {
        return "CPU Only";
    }
    return ncnn::get_gpu_info(0).device_name();
}

bool RealEsrganEngine::loadModel(
    AAssetManager* assetManager,
    const std::string& paramPath,
    const std::string& binPath,
    int modelScale,
    bool useVulkan,
    std::string& errorOut
) {
    unload();

    if (!assetManager) {
        errorOut = "AssetManager is null";
        return false;
    }

    auto net = std::make_unique<ncnn::Net>();
    const bool vulkanReady = useVulkan && ncnn::get_gpu_count() > 0;
    net->opt.use_vulkan_compute = vulkanReady;
    net->opt.use_fp16_packed = true;
    net->opt.use_fp16_storage = true;
    net->opt.use_fp16_arithmetic = true;
    net->opt.use_int8_storage = false;
    net->opt.num_threads = 4;

    if (net->load_param(assetManager, paramPath.c_str()) != 0) {
        errorOut = "Failed to load param: " + paramPath;
        return false;
    }
    if (net->load_model(assetManager, binPath.c_str()) != 0) {
        errorOut = "Failed to load bin: " + binPath;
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
    usingVulkan_ = vulkanReady;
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
                ex.input(inputIndex_, in);
                if (ex.extract(outputIndex_, out) != 0 || out.empty()) {
                    errorOut = "NCNN inference failed on tile";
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
