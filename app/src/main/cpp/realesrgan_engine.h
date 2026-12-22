#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include "net.h"

class RealEsrganEngine {
public:
    RealEsrganEngine() = default;
    ~RealEsrganEngine();

    bool loadModel(
        const std::string& paramPath,
        const std::string& binPath,
        int modelScale,
        bool useVulkan,
        std::string& errorOut
    );

    void unload();

    bool upscaleRgba(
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
    );

    int getModelScale() const { return modelScale_; }
    bool isUsingVulkan() const { return usingVulkan_; }
    bool isLoaded() const { return loaded_; }
    const std::string& getVulkanFallbackReason() const { return vulkanFallbackReason_; }

    static bool isVulkanAvailable();
    static std::string getGpuName();
    static std::string runSingleTileDiagnostic(
        const std::string& paramPath,
        const std::string& binPath,
        int tileSize,
        bool useFp16
    );

private:
    std::unique_ptr<ncnn::Net> net_;
    int modelScale_ = 4;
    int inputIndex_ = 0;
    int outputIndex_ = 0;
    bool usingVulkan_ = false;
    bool loaded_ = false;
    std::string vulkanFallbackReason_;
};
