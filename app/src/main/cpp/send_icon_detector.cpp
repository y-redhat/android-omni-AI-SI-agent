#include <jni.h>
#include <android/bitmap.h>
#include <algorithm>
#include <cmath>
#include <vector>
#include <utility>

namespace
{

    struct LockedBitmap
    {
        AndroidBitmapInfo info{};
        void *pixels = nullptr;
        bool locked = false;

        bool lock(JNIEnv *env, jobject bitmap)
        {
            if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
                info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
                AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
            {
                return false;
            }
            locked = true;
            return true;
        }

        // ★ unlock を必ず定義する
        void unlock(JNIEnv *env, jobject bitmap)
        {
            if (locked)
            {
                AndroidBitmap_unlockPixels(env, bitmap);
                locked = false;
            }
        }

        float gray(int x, int y) const
        {
            const auto *row = static_cast<const uint8_t *>(pixels) + y * info.stride;
            const auto *pixel = row + x * 4;
            return (pixel[0] + pixel[1] + pixel[2]) / 3.0f;
        }

        // ★ alpha値取得（0-255）
        uint8_t alpha(int x, int y) const
        {
            const auto *row = static_cast<const uint8_t *>(pixels) + y * info.stride;
            return row[x * 4 + 3];
        }
    };

} // namespace

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_example_aiagent_linealpha_send_NativeSendIconDetector_nativeDetect(
    JNIEnv *env, jobject,
    jobject screenshotBitmap, jobject templateBitmap,
    jint roiL, jint roiT, jint roiR, jint roiB)
{
    LockedBitmap screenshot;
    LockedBitmap templ;
    if (!screenshot.lock(env, screenshotBitmap))
        return nullptr;
    if (!templ.lock(env, templateBitmap))
    {
        screenshot.unlock(env, screenshotBitmap);
        return nullptr;
    }

    const int left = std::clamp(static_cast<int>(roiL), 0, static_cast<int>(screenshot.info.width));
    const int top = std::clamp(static_cast<int>(roiT), 0, static_cast<int>(screenshot.info.height));
    const int right = std::clamp(static_cast<int>(roiR), left, static_cast<int>(screenshot.info.width));
    const int bottom = std::clamp(static_cast<int>(roiB), top, static_cast<int>(screenshot.info.height));
    const int templateWidth = static_cast<int>(templ.info.width);
    const int templateHeight = static_cast<int>(templ.info.height);
    const int roiWidth = right - left;
    const int roiHeight = bottom - top;

    if (templateWidth <= 0 || templateHeight <= 0 ||
        templateWidth > roiWidth || templateHeight > roiHeight)
    {
        templ.unlock(env, templateBitmap);
        screenshot.unlock(env, screenshotBitmap);
        return nullptr;
    }

    constexpr int sampleStep = 2;
    constexpr int ALPHA_THRESHOLD = 128;

    std::vector<float> templateSamples;
    std::vector<std::pair<int, int>> templateOffsets;
    templateSamples.reserve((templateWidth / sampleStep + 1) *
                            (templateHeight / sampleStep + 1));
    templateOffsets.reserve(templateSamples.capacity());

    float templateSum = 0.0f;
    for (int y = 0; y < templateHeight; y += sampleStep)
    {
        for (int x = 0; x < templateWidth; x += sampleStep)
        {
            if (templ.alpha(x, y) < ALPHA_THRESHOLD)
                continue;
            const float value = templ.gray(x, y);
            templateSamples.push_back(value);
            templateOffsets.emplace_back(x, y);
            templateSum += value;
        }
    }

    const float count = static_cast<float>(templateSamples.size());
    if (count < 30.0f)
    {
        templ.unlock(env, templateBitmap);
        screenshot.unlock(env, screenshotBitmap);
        return nullptr;
    }

    const float templateMean = templateSum / count;
    float templateVariance = 0.0f;
    for (float value : templateSamples)
    {
        const float centered = value - templateMean;
        templateVariance += centered * centered;
    }
    if (templateVariance <= 1.0f)
    {
        templ.unlock(env, templateBitmap);
        screenshot.unlock(env, screenshotBitmap);
        return nullptr;
    }

    float bestScore = -1.0f;
    int bestX = left;
    int bestY = top;
    std::vector<float> candidateSamples(templateSamples.size());

    for (int y = top; y <= bottom - templateHeight; ++y)
    {
        for (int x = left; x <= right - templateWidth; ++x)
        {
            float candidateSum = 0.0f;
            for (size_t i = 0; i < templateOffsets.size(); ++i)
            {
                const auto &off = templateOffsets[i];
                const float value = screenshot.gray(x + off.first, y + off.second);
                candidateSamples[i] = value;
                candidateSum += value;
            }

            const float candidateMean = candidateSum / count;
            float covariance = 0.0f;
            float candidateVariance = 0.0f;
            for (size_t i = 0; i < templateSamples.size(); ++i)
            {
                const float templateCentered = templateSamples[i] - templateMean;
                const float candidateCentered = candidateSamples[i] - candidateMean;
                covariance += templateCentered * candidateCentered;
                candidateVariance += candidateCentered * candidateCentered;
            }
            if (candidateVariance <= 1.0f)
                continue;

            const float score = covariance / std::sqrt(templateVariance * candidateVariance);
            if (score > bestScore)
            {
                bestScore = score;
                bestX = x;
                bestY = y;
            }
        }
    }

    templ.unlock(env, templateBitmap);
    screenshot.unlock(env, screenshotBitmap);
    if (bestScore < 0.0f)
        return nullptr;

    jfloat values[] = {
        bestX + templateWidth / 2.0f,
        bestY + templateHeight / 2.0f,
        std::clamp(bestScore, 0.0f, 1.0f)};
    jfloatArray result = env->NewFloatArray(3);
    if (result != nullptr)
        env->SetFloatArrayRegion(result, 0, 3, values);
    return result;
}