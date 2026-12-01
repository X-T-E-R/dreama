// The depth model's staging: the frame is drawn small and read back for
// the model on the frame loop, the stage thread turns the readback into the
// model input, the depth thread runs the model in Java, and the stage thread
// normalises the result and uploads it as the map the warp samples. Each
// capture travels in one of DEPTH_PAIRS pairs of staging, so the stages of
// one map overlap the model's run on another.
#include "xr_renderer.h"
#include "xr_depthmap.h"
#include "xr_shaders.h"

// GL side of the depth model path: the downscale target the frame is
// rendered into, and the staging buffers it is read back through
int initDepthModel(XrCtx* ctx) {
    // nativeInit sets the size before any GL init runs, so a zero here means
    // that order broke
    if (ctx->depthTexW <= 0 || ctx->depthTexH <= 0) {
        LOGE("depth size not set before the depth model init");
        return 0;
    }
    const int w = ctx->depthTexW;
    const int h = ctx->depthTexH;
    const size_t count = (size_t)w * h;

    if (!linkProgram(&ctx->downscaleProgram, DOWNSCALE_FRAGMENT_SRC, "downscale")) {
        return 0;
    }
    ctx->downscaleTexMatrixUniform = glGetUniformLocation(ctx->downscaleProgram, "u_texmatrix");
    ctx->downscaleCropUniform = glGetUniformLocation(ctx->downscaleProgram, "u_crop");
    ctx->downscaleHdrTransferUniform = glGetUniformLocation(ctx->downscaleProgram, "u_hdrTransfer");
    glUseProgram(ctx->downscaleProgram);
    glUniform1i(glGetUniformLocation(ctx->downscaleProgram, "u_texture"), 0);
    glUniform1i(ctx->downscaleHdrTransferUniform, XR_VIDEO_TRANSFER_SDR);
    // One destination texel on each axis, so the box filter spans one texel
    // of the map at any size. Fixed for the session, so set once here.
    glUniform2f(glGetUniformLocation(ctx->downscaleProgram, "u_texel"),
                1.0f / (float)w, 1.0f / (float)h);
    glUniform4f(ctx->downscaleCropUniform, 0.0f, 0.0f, 1.0f, 1.0f);

    glGenTextures(1, &ctx->downscaleTexture);
    glBindTexture(GL_TEXTURE_2D, ctx->downscaleTexture);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);

    glGenFramebuffers(1, &ctx->downscaleFbo);
    glBindFramebuffer(GL_FRAMEBUFFER, ctx->downscaleFbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                           ctx->downscaleTexture, 0);
    GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    if (status != GL_FRAMEBUFFER_COMPLETE) {
        LOGE("downscale framebuffer incomplete: 0x%x", status);
        return 0;
    }

    // The depth thread gets its own context in the same share group for the
    // model, and the stage thread another, so it can map the readbacks and
    // upload into the back depth texture while the frame loop draws and the
    // model runs
    const EGLint contextAttribs[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    const EGLint pbufferAttribs[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };
    ctx->depthContext = eglCreateContext(ctx->eglDisplay, ctx->eglConfig, ctx->eglContext,
                                         contextAttribs);
    if (ctx->depthContext == EGL_NO_CONTEXT) {
        LOGE("depth thread context creation failed: %d", eglGetError());
        return 0;
    }
    ctx->depthPbuffer = eglCreatePbufferSurface(ctx->eglDisplay, ctx->eglConfig, pbufferAttribs);
    if (ctx->depthPbuffer == EGL_NO_SURFACE) {
        LOGE("depth thread pbuffer creation failed: %d", eglGetError());
        return 0;
    }
    ctx->depthStageContext = eglCreateContext(ctx->eglDisplay, ctx->eglConfig, ctx->eglContext,
                                              contextAttribs);
    if (ctx->depthStageContext == EGL_NO_CONTEXT) {
        LOGE("depth stage context creation failed: %d", eglGetError());
        return 0;
    }
    ctx->depthStagePbuffer = eglCreatePbufferSurface(ctx->eglDisplay, ctx->eglConfig,
                                                     pbufferAttribs);
    if (ctx->depthStagePbuffer == EGL_NO_SURFACE) {
        LOGE("depth stage pbuffer creation failed: %d", eglGetError());
        return 0;
    }

    // Slot 0 is what fillSyntheticDepth and depthReadIndex both start on, so
    // the first real upload has to land somewhere else
    ctx->depthWriteIndex = 1;
    atomic_init(&ctx->depthStagedIndex, 0);
    atomic_init(&ctx->depthLastPair, 0);

    // Storage only: each capture reads back into its pair's and the stage
    // thread maps it later, so nothing is ever uploaded into them
    glGenBuffers(DEPTH_PAIRS, ctx->depthPbos);
    for (int i = 0; i < DEPTH_PAIRS; i++) {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, ctx->depthPbos[i]);
        glBufferData(GL_PIXEL_PACK_BUFFER, (GLsizeiptr)(count * 4), NULL, GL_STREAM_READ);
    }
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);

    int pairsOk = 1;
    for (int i = 0; i < DEPTH_PAIRS; i++) {
        ctx->modelInput[i] = malloc(count * 3 * sizeof(float));
        ctx->modelOutput[i] = malloc(count * sizeof(float));
        ctx->pairLuma[i] = calloc(count, 1);
        pairsOk = pairsOk && ctx->modelInput[i] != NULL && ctx->modelOutput[i] != NULL
                && ctx->pairLuma[i] != NULL;
    }
    int logoOk = depthLogoAlloc(&ctx->depthLogo, w, h);
    ctx->depthUploadBuf = malloc(count * 4);
    ctx->depthNorm = malloc(count * sizeof(float));
    ctx->depthTau = malloc(count * sizeof(float));
    ctx->depthLow = malloc(count * sizeof(float));
    ctx->depthScratch = malloc(count * sizeof(float));
    ctx->depthLogoFlat = malloc(count * sizeof(float));
    ctx->depthColSums = malloc((size_t)w * sizeof(float));
    int subW = (w + DEPTH_STATS_STRIDE - 1) / DEPTH_STATS_STRIDE;
    int subH = (h + DEPTH_STATS_STRIDE - 1) / DEPTH_STATS_STRIDE;
    ctx->depthSubCap = subW * subH;
    ctx->depthSubRaw = malloc((size_t)ctx->depthSubCap * sizeof(float));
    ctx->depthSubTau = malloc((size_t)ctx->depthSubCap * sizeof(float));
    ctx->depthSubNorm = malloc((size_t)ctx->depthSubCap * sizeof(float));
    if (!pairsOk || !logoOk || ctx->depthUploadBuf == NULL || ctx->depthNorm == NULL ||
            ctx->depthTau == NULL || ctx->depthLow == NULL ||
            ctx->depthScratch == NULL || ctx->depthLogoFlat == NULL ||
            ctx->depthColSums == NULL ||
            ctx->depthSubRaw == NULL || ctx->depthSubTau == NULL ||
            ctx->depthSubNorm == NULL) {
        LOGE("depth staging buffer allocation failed");
        return 0;
    }

    // Dedicated fine-resolution (model-input sized) bar detector for localMedia
    // depth cropping, completely independent of ambilight's 32x32 sample pass.
    if (ctx->localMedia) {
        glGenTextures(1, &ctx->depthBarTexture);
        glBindTexture(GL_TEXTURE_2D, ctx->depthBarTexture);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glGenFramebuffers(1, &ctx->depthBarFbo);
        glBindFramebuffer(GL_FRAMEBUFFER, ctx->depthBarFbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                               ctx->depthBarTexture, 0);
        GLenum barStatus = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        if (barStatus != GL_FRAMEBUFFER_COMPLETE) {
            LOGW("depth bar detector FBO incomplete (0x%x), depth crop disabled", barStatus);
            glDeleteFramebuffers(1, &ctx->depthBarFbo);
            glDeleteTextures(1, &ctx->depthBarTexture);
            ctx->depthBarFbo = 0;
            ctx->depthBarTexture = 0;
        }
        else {
            glGenBuffers(1, &ctx->depthBarPbo);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, ctx->depthBarPbo);
            glBufferData(GL_PIXEL_PACK_BUFFER, (GLsizeiptr)(count * 4), NULL, GL_STREAM_READ);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        }
    }

    // Plan native-resolution ring memory within the ~300 MB VRAM cap (reducing
    // ring length before ever bypassing; never downscaling source resolution).
    // Eligibility and rate come from nativeInit (xr_depthalign.h, start order).
    ctx->alignRingSlots = 0;
    ctx->alignRingW = 0;
    ctx->alignRingH = 0;
    ctx->alignRingOverCap = 0;
    int ringEligible = atomic_load_explicit(&ctx->depthAlignedEligible, memory_order_acquire);
    if (ringEligible) {
        float initFps = ctx->streamFps > 0 ? (float)ctx->streamFps : 30.0f;
        if (atomic_load_explicit(&ctx->depthAlignedLiveGated, memory_order_relaxed)) {
            // The stream's own rate, as nativeInit was given it
            uint32_t fpsBits = atomic_load_explicit(&ctx->depthAlignedFpsBits, memory_order_relaxed);
            memcpy(&initFps, &fpsBits, sizeof(initFps));
        }
        size_t plannedBytes = 0;
        ctx->alignRingSlots = depthAlignInitRingSlots(ringEligible, ctx->videoWidth, ctx->videoHeight,
                                                      w, h, initFps,
                                                      &ctx->alignRingW, &ctx->alignRingH,
                                                      &plannedBytes, &ctx->alignRingOverCap);
        if (ctx->alignRingSlots <= 0) {
            ctx->alignRingSlots = 0;
            ctx->alignRingGlFailed = 1;
            ctx->alignRingOverCap = 1;
            LOGEV("depth align bypassed: source %dx%d @ %.0f fps needs %.1f MiB (> %.0f MiB VRAM cap)",
                  ctx->videoWidth, ctx->videoHeight, initFps,
                  (double)plannedBytes / (1024.0 * 1024.0),
                  (double)DEPTH_ALIGN_VRAM_BUDGET_BYTES / (1024.0 * 1024.0));
        }
        else {
            depthAlignSetCapacity(&ctx->alignRing, ctx->alignRingSlots);
            unsigned char* flat = malloc(count * 4);
            if (flat != NULL) {
                memset(flat, 128, count * 4);
                glGenTextures(ctx->alignRingSlots, ctx->alignDepthTex);
                for (int i = 0; i < ctx->alignRingSlots; i++) {
                    glBindTexture(GL_TEXTURE_2D, ctx->alignDepthTex[i]);
                    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, flat);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                }
                free(flat);
            }
            else {
                ctx->alignRingSlots = 0;
                ctx->alignRingGlFailed = 1;
                LOGW("depth align: could not allocate flat seed buffer for depth ring");
            }
        }
    }

    LOGI("depth model staging ready at %dx%d (stats grid %dx%d)", w, h, subW, subH);
    return 1;
}

static int pairOk(jint pair) {
    return pair >= 0 && pair < DEPTH_PAIRS;
}

JNIEXPORT jobject JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeGetModelInput(JNIEnv* env, jobject thiz,
                                                                jlong handle, jint pair) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || !pairOk(pair) || ctx->modelInput[pair] == NULL) {
        return NULL;
    }
    return (*env)->NewDirectByteBuffer(env, ctx->modelInput[pair],
                                       (jlong)ctx->depthTexW * ctx->depthTexH * 3 * sizeof(float));
}

JNIEXPORT jobject JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeGetModelOutput(JNIEnv* env, jobject thiz,
                                                                 jlong handle, jint pair) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || !pairOk(pair) || ctx->modelOutput[pair] == NULL) {
        return NULL;
    }
    return (*env)->NewDirectByteBuffer(env, ctx->modelOutput[pair],
                                       (jlong)ctx->depthTexW * ctx->depthTexH * sizeof(float));
}

// Draws the current frame into the downscale target and asks for it back into
// the pair's pixel buffer. Nothing waits here: a readback straight into memory
// drains the whole GPU queue, which at 90 Hz is most of a frame gone. The
// stage thread waits on the fence left behind here and maps the buffer into
// the pair's model input, in nativeFinishDepthCapture, on a thread with no
// frame deadline to miss. Java only hands over a pair nothing else is using.
static jlong captureDepthInputImpl(XrCtx* ctx, const float* texMatrix, int pair,
                                   int alignSlot, uint64_t alignSeq) {
    if (ctx == NULL || ctx->depthPbos[0] == 0 || !pairOk(pair)) {
        return 0;
    }
    const int w = ctx->depthTexW;
    const int h = ctx->depthTexH;
    int64_t startNs = nowNs();
    int gpuSlot = gpuTimerStageBegin(ctx, GPU_STAGE_DEPTH);

    glBindFramebuffer(GL_FRAMEBUFFER, ctx->downscaleFbo);
    glViewport(0, 0, w, h);
    if (ctx->srgbWriteControl) {
        glDisable(GL_FRAMEBUFFER_SRGB_EXT);
    }

    // Advance any ~200 ms crop cross-fade and snapshot the active crop rect for
    // this pair (PC streaming stays uncropped).
    depthCropTickFade(&ctx->depthCrop, startNs);
    DepthCropRect crop = (ctx->localMedia && ctx->depthCropEnabled)
            ? ctx->depthCrop.rect : depthCropFull();
    ctx->pairCrop[pair] = crop;
    ctx->pairAlignSlot[pair] = alignSlot;
    ctx->pairAlignSeq[pair] = alignSeq;
    // Tag each captured source frame with the seek/reset/new-video generation
    // active when it was captured so pre-seek in-flight frames never consume a
    // post-seek convergence snap.
    ctx->pairSeekSeq[pair] = atomic_load_explicit(&ctx->depthSeekSeq, memory_order_acquire);
    ctx->pairNewVideoSeq[pair] = atomic_load_explicit(&ctx->depthNewVideoSeq, memory_order_acquire);
    ctx->pairAlignResetSeq[pair] = atomic_load_explicit(&ctx->depthAlignResetSeq, memory_order_acquire);

    glUseProgram(ctx->downscaleProgram);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, ctx->oesTexture);
    glUniformMatrix4fv(ctx->downscaleTexMatrixUniform, 1, GL_FALSE, texMatrix);
    glUniform4f(ctx->downscaleCropUniform, crop.x0, crop.y0, crop.w, crop.h);
    glUniform1i(ctx->downscaleHdrTransferUniform,
                atomic_load_explicit(&ctx->videoHdrTransfer, memory_order_relaxed));

    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 16, VERTEX_DATA);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 16, VERTEX_DATA + 2);
    glEnableVertexAttribArray(1);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);

    glBindBuffer(GL_PIXEL_PACK_BUFFER, ctx->depthPbos[pair]);
    glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    if (ctx->captureFences[pair] != NULL) {
        // Only reachable if Java handed out a pair still in use, and a fence
        // nothing ever waited on would otherwise leak here
        glDeleteSync(ctx->captureFences[pair]);
    }

    // Fence first, flush second, and the order is the whole point: a flush
    // only pushes out what is already in this context's queue, so flushing
    // before the fence exists leaves the fence itself sitting unflushed. The
    // stage thread waits on it from another context and cannot flush this
    // one on our behalf, so it would block until this thread happened to
    // flush for some unrelated reason.
    ctx->captureFences[pair] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    gpuTimerStageEnd(ctx, GPU_STAGE_DEPTH, gpuSlot);
    glFlush();
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);

    int64_t elapsed = nowNs() - startNs;
    ctx->frameProf.curDepthCapNs += elapsed;
    return elapsed;
}

JNIEXPORT jlong JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeCaptureDepthInput(JNIEnv* env, jobject thiz,
                                                                    jlong handle,
                                                                    jfloatArray texMatrixArr,
                                                                    jint pair) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return 0;
    }
    float texMatrix[16];
    (*env)->GetFloatArrayRegion(env, texMatrixArr, 0, 16, texMatrix);
    return captureDepthInputImpl(ctx, texMatrix, pair, -1, 0);
}

JNIEXPORT jlong JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeCaptureDepthInputForSlot(
        JNIEnv* env, jobject thiz, jlong handle, jfloatArray texMatrixArr,
        jint pair, jint alignSlot, jlong alignSeq) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return 0;
    }
    float texMatrix[16];
    (*env)->GetFloatArrayRegion(env, texMatrixArr, 0, 16, texMatrix);
    return captureDepthInputImpl(ctx, texMatrix, pair, alignSlot, (uint64_t)alignSeq);
}

// The scene cut detector, on the capture just copied into the pair's model
// input. Captures are finished in the order they were taken, so the detector
// steps through them in order, and what it finds stays with the pair until
// the map made from it goes up.
static void depthCutCheck(XrCtx* ctx, int pair, int w, int h) {
    ctx->pairCutFlags[pair] = 0;
    ctx->pairReturnedToBefore[pair] = 0;
    int level = ctx->depthCutLevel;
    if (level == 0) {
        depthCutClear(&ctx->depthCut);
        return;
    }

    DepthThumb thumb;
    depthThumbMake(&thumb, ctx->modelInput[pair], w, h);
    int wasPending = ctx->depthCut.pending;
    // What the detector is about to judge, taken before the step moves it on
    int trace = level >= 2;
    float td = -1.0f, th = -1.0f, td2 = -1.0f, th2 = -1.0f, tcorr = 0.0f;
    float tout = 0.0f, tback = 0.0f;
    if (trace && ctx->depthCut.haveLast) {
        const DepthCut* c = &ctx->depthCut;
        td = depthThumbDiff(&thumb, &c->last);
        th = depthThumbHistDiff(&thumb, &c->last);
        tcorr = depthThumbCorr(&thumb, &c->last);
        tout = td / fmaxf(c->lastDiff, 1e-4f);
        if (c->haveOlder) {
            td2 = depthThumbDiff(&thumb, &c->older);
            th2 = depthThumbHistDiff(&thumb, &c->older);
            tback = td2 / fmaxf(td, 1e-4f);
        }
    }
    float diff, hist;
    int cut = depthCutStep(&ctx->depthCut, &thumb, &diff, &hist);
    ctx->pairCutFlags[pair] = cut;
    ctx->pairReturnedToBefore[pair] = (wasPending && !(cut & DEPTH_CUT_CONFIRMED)) ? 1 : 0;
    ctx->depthCutChecks++;
    if (trace) {
        // One fixed line per capture, for a parser: the count of captures
        // checked, d and h against the last capture, d2 and h2 against the one
        // two back (-1 where there is none), the grid's correlation with the
        // last one's, out as d over the last step's d, back as d2 over d, and
        // what this capture fired. A confirmation's gates were measured on
        // the jump, so read them on the line before it.
        LOGI("depth cutv %ld d %.4f h %.4f d2 %.4f h2 %.4f corr %.3f out %.2f back %.2f "
             "jump %d cut %d", ctx->depthCutChecks, td, th, td2, th2, tcorr, tout, tback,
             (cut & DEPTH_CUT_JUMP) != 0, (cut & DEPTH_CUT_CONFIRMED) != 0);
    }
    depthResetsSet(&ctx->depthResets, pair, depthCutResets(cut));
    if (!(cut & DEPTH_CUT_CONFIRMED)) {
        return;
    }

    int64_t now = nowNs();
    if (ctx->depthCutLogNs != 0 && now - ctx->depthCutLogNs < DEPTH_CUT_LOG_NS) {
        ctx->depthCutUnlogged++;
        return;
    }
    if (ctx->depthCutUnlogged > 0) {
        LOGEV("depth cut: diff %.3f hist %.3f corr %.2f, %d more not logged", diff, hist,
              ctx->depthCut.corr, ctx->depthCutUnlogged);
    }
    else {
        LOGEV("depth cut: diff %.3f hist %.3f corr %.2f", diff, hist, ctx->depthCut.corr);
    }
    ctx->depthCutLogNs = now;
    ctx->depthCutUnlogged = 0;
}

// Waits for a pair's readback to land, then copies it out of the pixel buffer
// into the pair's model input. Rows are flipped on the way: GL hands back the
// bottom row first and the model wants the image the right way up, since
// monocular depth leans heavily on which way is down. Runs on the stage thread
// as soon as the capture is queued, while the model runs the other pair, and
// the scene cut detector looks at it there. Returns the time it took, or -1
// when the buffer could not be mapped and there is nothing to run the model
// on.
JNIEXPORT jlong JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeFinishDepthCapture(JNIEnv* env, jobject thiz,
                                                                     jlong handle, jint pair) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || ctx->depthPbos[0] == 0 || !pairOk(pair)) {
        return -1;
    }
    const int w = ctx->depthTexW;
    const int h = ctx->depthTexH;
    int64_t startNs = nowNs();
    const int slot = pair;
    // Nothing found yet, so a capture that cannot be mapped carries nothing
    depthResetsSet(&ctx->depthResets, pair, 0);

    GLsync fence = ctx->captureFences[slot];
    if (fence != NULL) {
        // Checked rather than discarded: on a timeout the map below still
        // hands back a buffer, so the frame would be normalised from whatever
        // the transfer had managed and the depth map would go subtly wrong
        // with nothing in the log to say why. Half a second is long past
        // anything a readback this small can take, so this firing means the
        // fence never landed rather than that the GPU was busy.
        if (glClientWaitSync(fence, 0, CAPTURE_FENCE_TIMEOUT_NS) == GL_TIMEOUT_EXPIRED) {
            LOGW("depth capture: readback fence timed out, frame may be torn");
        }
        glDeleteSync(fence);
        ctx->captureFences[slot] = NULL;
    }

    glBindBuffer(GL_PIXEL_PACK_BUFFER, ctx->depthPbos[slot]);
    const unsigned char* pixels = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0,
                                                   (GLsizeiptr)w * h * 4, GL_MAP_READ_BIT);
    int64_t mappedNs = nowNs();
    if (pixels == NULL) {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        LOGW("depth readback could not be mapped: 0x%x", glGetError());
        return -1;
    }

    // Upload the raw bottom-up RGBA8 guide colour directly for GPU post-processing
    // while pixels are already mapped, eliminating the CPU float->u8 roundtrip.
    ctx->pairHasGuideTex[pair] = 0;
    ctx->pairGuideUploadNs[pair] = 0;
    if (ctx->localMedia && ctx->gpuPostReady
            && atomic_load_explicit(&ctx->depthGpuPostEnabled, memory_order_relaxed)) {
        int64_t g0 = nowNs();
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, ctx->gpuGuideTex[pair]);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        ctx->pairGuideUploadNs[pair] = nowNs() - g0;
        ctx->pairHasGuideTex[pair] = 1;
    }

    // Bundled LiteRT 1.4.2 GPU delegate exports no GL texture/SSBO tensor binding
    // API, so input still passes through a CPU ByteBuffer; ARM NEON vectorisation
    // converts 8 RGBA8 pixels per iteration into top-down float32 RGB, and grabs
    // bottom-up uint8 luma for static-overlay protection while pixels are hot.
    int64_t convStartNs = nowNs();
    depthRgbaToLumaU8(pixels, ctx->pairLuma[pair], w, h);
    depthRgbaToRgbFloat(pixels, ctx->modelInput[pair], w, h);
    int64_t convDoneNs = nowNs();

    glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    depthCutCheck(ctx, pair, w, h);
    int64_t cutDoneNs = nowNs();

    ctx->profInputCount++;
    ctx->profInputWaitNs += (mappedNs - startNs);
    ctx->profInputConvNs += (convDoneNs - convStartNs);
    ctx->profInputCutNs += (cutDoneNs - convDoneNs);
    return cutDoneNs - startNs;
}

static void destroyContext(XrCtx* ctx, EGLContext* context, EGLSurface* surface) {
    if (*surface != EGL_NO_SURFACE) {
        eglDestroySurface(ctx->eglDisplay, *surface);
        *surface = EGL_NO_SURFACE;
    }
    if (*context != EGL_NO_CONTEXT) {
        eglDestroyContext(ctx->eglDisplay, *context);
        *context = EGL_NO_CONTEXT;
    }
    eglReleaseThread();
}

static jboolean bindContext(XrCtx* ctx, EGLContext* context, EGLSurface* surface,
                            const char* who) {
    if (!eglMakeCurrent(ctx->eglDisplay, *surface, *surface, *context)) {
        LOGE("%s eglMakeCurrent failed: %d", who, eglGetError());
        // The thread gives up without the unbind that would free them, so
        // they go here
        destroyContext(ctx, context, surface);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static void unbindContext(XrCtx* ctx, EGLContext* context, EGLSurface* surface) {
    eglMakeCurrent(ctx->eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    destroyContext(ctx, context, surface);
}

// Binds the depth thread's context. Called once from that thread before it
// touches GL or creates the delegate.
JNIEXPORT jboolean JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeBindDepthContext(JNIEnv* env, jobject thiz, jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return JNI_FALSE;
    }
    return bindContext(ctx, &ctx->depthContext, &ctx->depthPbuffer, "depth thread");
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeUnbindDepthContext(JNIEnv* env, jobject thiz, jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return;
    }
    unbindContext(ctx, &ctx->depthContext, &ctx->depthPbuffer);
}

// The model will make no map this session, so the splash stops waiting for
// one. Any thread.
JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeDepthGaveUp(JNIEnv* env, jobject thiz,
                                                              jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx != NULL) {
        atomic_store_explicit(&ctx->depthGaveUp, 1, memory_order_relaxed);
    }
}

// Creates a single-channel or RGBA texture at depth map resolution on depthStageContext.
static GLuint makeStageTex(int w, int h, GLint internalFormat, GLenum format,
                           GLenum type, GLint filter) {
    GLuint tex = 0;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexImage2D(GL_TEXTURE_2D, 0, internalFormat, w, h, 0, format, type, NULL);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    return tex;
}

static void destroyDepthGpuPost(XrCtx* ctx) {
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    if (ctx->gpuEmaFbos[0] != 0 || ctx->gpuEmaFbos[1] != 0) {
        glDeleteFramebuffers(2, ctx->gpuEmaFbos);
        ctx->gpuEmaFbos[0] = ctx->gpuEmaFbos[1] = 0;
    }
    if (ctx->gpuBlurFbos[0] != 0 || ctx->gpuBlurFbos[1] != 0) {
        glDeleteFramebuffers(2, ctx->gpuBlurFbos);
        ctx->gpuBlurFbos[0] = ctx->gpuBlurFbos[1] = 0;
    }
    if (ctx->gpuLogoFlatFbo != 0) {
        glDeleteFramebuffers(1, &ctx->gpuLogoFlatFbo);
        ctx->gpuLogoFlatFbo = 0;
    }
    if (ctx->gpuSlotFbos[0] != 0) {
        glDeleteFramebuffers(DEPTH_TEX_COUNT, ctx->gpuSlotFbos);
        memset(ctx->gpuSlotFbos, 0, sizeof(ctx->gpuSlotFbos));
    }
    if (ctx->alignDepthSlotFbos[0] != 0 && ctx->alignRingSlots > 0) {
        glDeleteFramebuffers(ctx->alignRingSlots, ctx->alignDepthSlotFbos);
        memset(ctx->alignDepthSlotFbos, 0, sizeof(ctx->alignDepthSlotFbos));
    }
    ctx->alignDepthSlotFbosReady = 0;
    if (ctx->gpuRawTex != 0) {
        glDeleteTextures(1, &ctx->gpuRawTex);
        ctx->gpuRawTex = 0;
    }
    if (ctx->gpuLogoTex != 0) {
        glDeleteTextures(1, &ctx->gpuLogoTex);
        ctx->gpuLogoTex = 0;
    }
    if (ctx->gpuLogoFlatTex != 0) {
        glDeleteTextures(1, &ctx->gpuLogoFlatTex);
        ctx->gpuLogoFlatTex = 0;
    }
    if (ctx->gpuGuideTex[0] != 0) {
        glDeleteTextures(DEPTH_PAIRS, ctx->gpuGuideTex);
        memset(ctx->gpuGuideTex, 0, sizeof(ctx->gpuGuideTex));
    }
    if (ctx->gpuEmaTex[0] != 0 || ctx->gpuEmaTex[1] != 0) {
        glDeleteTextures(2, ctx->gpuEmaTex);
        ctx->gpuEmaTex[0] = ctx->gpuEmaTex[1] = 0;
    }
    if (ctx->gpuNormTex != 0) {
        glDeleteTextures(1, &ctx->gpuNormTex);
        ctx->gpuNormTex = 0;
    }
    if (ctx->gpuBlurTex[0] != 0 || ctx->gpuBlurTex[1] != 0) {
        glDeleteTextures(2, ctx->gpuBlurTex);
        ctx->gpuBlurTex[0] = ctx->gpuBlurTex[1] = 0;
    }
    if (ctx->gpuPostVbo != 0) {
        glDeleteBuffers(1, &ctx->gpuPostVbo);
        ctx->gpuPostVbo = 0;
    }
    if (ctx->gpuEmaNormProgram != 0) {
        glDeleteProgram(ctx->gpuEmaNormProgram);
        ctx->gpuEmaNormProgram = 0;
    }
    if (ctx->gpuBlurProgram != 0) {
        glDeleteProgram(ctx->gpuBlurProgram);
        ctx->gpuBlurProgram = 0;
    }
    if (ctx->gpuRemapOnlyProgram != 0) {
        glDeleteProgram(ctx->gpuRemapOnlyProgram);
        ctx->gpuRemapOnlyProgram = 0;
    }
    if (ctx->gpuRemapProgram != 0) {
        glDeleteProgram(ctx->gpuRemapProgram);
        ctx->gpuRemapProgram = 0;
    }
    ctx->gpuPostReady = 0;
    ctx->gpuEmaValid = 0;
    ctx->gpuEmaIndex = 0;
}

void depthDeleteSharedGl(XrCtx* ctx) {
    for (int i = 0; i < DEPTH_TEX_COUNT; i++) {
        if (ctx->depthFences[i] != NULL) {
            glDeleteSync(ctx->depthFences[i]);
            ctx->depthFences[i] = NULL;
        }
    }
    for (int i = 0; i < DEPTH_ALIGN_RING_SLOTS; i++) {
        if (ctx->alignDepthFences[i] != NULL) {
            glDeleteSync(ctx->alignDepthFences[i]);
            ctx->alignDepthFences[i] = NULL;
        }
    }
    if (ctx->alignDepthTex[0] != 0 && ctx->alignRingSlots > 0) {
        glDeleteTextures(ctx->alignRingSlots, ctx->alignDepthTex);
        memset(ctx->alignDepthTex, 0, sizeof(ctx->alignDepthTex));
    }
    for (int i = 0; i < DEPTH_PAIRS; i++) {
        if (ctx->captureFences[i] != NULL) {
            glDeleteSync(ctx->captureFences[i]);
            ctx->captureFences[i] = NULL;
        }
    }
    glDeleteBuffers(DEPTH_PAIRS, ctx->depthPbos);
    memset(ctx->depthPbos, 0, sizeof(ctx->depthPbos));
}

void depthFreeHeap(XrCtx* ctx) {
    for (int i = 0; i < DEPTH_PAIRS; i++) {
        free(ctx->modelInput[i]);
        ctx->modelInput[i] = NULL;
        free(ctx->modelOutput[i]);
        ctx->modelOutput[i] = NULL;
        free(ctx->pairLuma[i]);
        ctx->pairLuma[i] = NULL;
    }
    depthLogoFree(&ctx->depthLogo);
    free(ctx->depthUploadBuf);
    ctx->depthUploadBuf = NULL;
    free(ctx->depthNorm);
    ctx->depthNorm = NULL;
    free(ctx->depthTau);
    ctx->depthTau = NULL;
    free(ctx->depthLow);
    ctx->depthLow = NULL;
    free(ctx->depthScratch);
    ctx->depthScratch = NULL;
    free(ctx->depthLogoFlat);
    ctx->depthLogoFlat = NULL;
    free(ctx->depthColSums);
    ctx->depthColSums = NULL;
    free(ctx->depthSubRaw);
    ctx->depthSubRaw = NULL;
    free(ctx->depthSubTau);
    ctx->depthSubTau = NULL;
    free(ctx->depthSubNorm);
    ctx->depthSubNorm = NULL;
}

// What the render thread's teardown left when a depth worker outlived it
// (DepthCtxOrphan on the Java side): the workers' EGL contexts, the shared
// objects they used, the depth staging and XrCtx itself. Called exactly once,
// by whichever thread is last: a worker that still has its own context
// current, or the render thread once every worker has unbound. The session,
// the swapchains and the render thread's context went in nativeDestroy.
JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeFreeOrphanedCtx(JNIEnv* env, jclass clazz,
                                                                  jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return;
    }
    if (ctx->eglDisplay != EGL_NO_DISPLAY) {
        EGLContext current = eglGetCurrentContext();
        int stageCurrent = current != EGL_NO_CONTEXT && current == ctx->depthStageContext;
        int depthCurrent = current != EGL_NO_CONTEXT && current == ctx->depthContext;
        // Framebuffers belong to the context that made them, so the stage
        // thread's go only while its own context is current
        if (stageCurrent) {
            destroyDepthGpuPost(ctx);
        }
        // Everything else is the share group's. With no context of the group
        // current they go with its last context below instead.
        if (stageCurrent || depthCurrent) {
            depthDeleteSharedGl(ctx);
        }
        eglMakeCurrent(ctx->eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        // destroyContext releases the thread too
        destroyContext(ctx, &ctx->depthStageContext, &ctx->depthStagePbuffer);
        destroyContext(ctx, &ctx->depthContext, &ctx->depthPbuffer);
    }
    depthFreeHeap(ctx);
    xrCtxFree(ctx);
    LOGW("orphaned XrCtx freed after its depth worker ended");
}

// Initialises GPU depth post-processing shaders, textures and FBOs on
// depthStageContext (FBOs are per-context in GLES 3.0 and not shared).
// PC streaming (!localMedia) leaves its existing CPU path untouched.
static void initDepthGpuPost(XrCtx* ctx) {
    ctx->gpuPostReady = 0;
    if (!ctx->localMedia) {
        return;
    }
    const char* glExts = (const char*)glGetString(GL_EXTENSIONS);
    if (glExts == NULL || strstr(glExts, "GL_EXT_color_buffer_float") == NULL) {
        LOGW("depth GPU post: GL_EXT_color_buffer_float unavailable, using CPU path");
        return;
    }

    const int w = ctx->depthTexW;
    const int h = ctx->depthTexH;

    if (!linkProgram(&ctx->gpuEmaNormProgram, DEPTH_EMA_NORM_FRAGMENT_SRC, "depth ema/norm")
            || !linkProgram(&ctx->gpuBlurProgram, DEPTH_BLUR_FRAGMENT_SRC, "depth blur")
            || !linkProgram(&ctx->gpuRemapOnlyProgram, DEPTH_REMAP_ONLY_FRAGMENT_SRC, "depth remap only")
            || !linkProgram(&ctx->gpuRemapProgram, DEPTH_REMAP_PACK_FRAGMENT_SRC, "depth remap")) {
        destroyDepthGpuPost(ctx);
        return;
    }

    ctx->gpuEmaSizeUniform = glGetUniformLocation(ctx->gpuEmaNormProgram, "u_size");
    ctx->gpuEmaAlphaUniform = glGetUniformLocation(ctx->gpuEmaNormProgram, "u_alpha");
    ctx->gpuEmaSeedUniform = glGetUniformLocation(ctx->gpuEmaNormProgram, "u_seed");
    ctx->gpuEmaFallbackLoUniform = glGetUniformLocation(ctx->gpuEmaNormProgram, "u_fallbackLo");
    ctx->gpuEmaRangeLoUniform = glGetUniformLocation(ctx->gpuEmaNormProgram, "u_rangeLo");
    ctx->gpuEmaRangeScaleUniform = glGetUniformLocation(ctx->gpuEmaNormProgram, "u_rangeScale");
    ctx->gpuEmaGammaUniform = glGetUniformLocation(ctx->gpuEmaNormProgram, "u_gamma");
    ctx->gpuEmaPrevCropUniform = glGetUniformLocation(ctx->gpuEmaNormProgram, "u_prevCrop");
    ctx->gpuEmaCurCropUniform = glGetUniformLocation(ctx->gpuEmaNormProgram, "u_curCrop");
    ctx->gpuEmaCropChangedUniform = glGetUniformLocation(ctx->gpuEmaNormProgram, "u_cropChanged");
    glUseProgram(ctx->gpuEmaNormProgram);
    glUniform1i(glGetUniformLocation(ctx->gpuEmaNormProgram, "u_raw"), 0);
    glUniform1i(glGetUniformLocation(ctx->gpuEmaNormProgram, "u_prevEma"), 1);
    glUniform2i(ctx->gpuEmaSizeUniform, w, h);
    glUniform1f(ctx->gpuEmaGammaUniform, DEPTH_GAMMA_DEFAULT);
    glUniform4f(ctx->gpuEmaPrevCropUniform, 0.0f, 0.0f, 1.0f, 1.0f);
    glUniform4f(ctx->gpuEmaCurCropUniform, 0.0f, 0.0f, 1.0f, 1.0f);
    glUniform1f(ctx->gpuEmaCropChangedUniform, 0.0f);

    ctx->gpuBlurStepUniform = glGetUniformLocation(ctx->gpuBlurProgram, "u_step");
    ctx->gpuBlurRadiusUniform = glGetUniformLocation(ctx->gpuBlurProgram, "u_radius");
    glUseProgram(ctx->gpuBlurProgram);
    glUniform1i(glGetUniformLocation(ctx->gpuBlurProgram, "u_src"), 0);

    ctx->gpuRemapOnlyOnUniform = glGetUniformLocation(ctx->gpuRemapOnlyProgram, "u_remapping");
    ctx->gpuRemapOnlyConvUniform = glGetUniformLocation(ctx->gpuRemapOnlyProgram, "u_conv");
    ctx->gpuRemapOnlyKgUniform = glGetUniformLocation(ctx->gpuRemapOnlyProgram, "u_kg");
    ctx->gpuRemapOnlyKlUniform = glGetUniformLocation(ctx->gpuRemapOnlyProgram, "u_kl");
    ctx->gpuRemapOnlyConeOnUniform = glGetUniformLocation(ctx->gpuRemapOnlyProgram, "u_coneOn");
    glUseProgram(ctx->gpuRemapOnlyProgram);
    glUniform1i(glGetUniformLocation(ctx->gpuRemapOnlyProgram, "u_norm"), 0);
    glUniform1i(glGetUniformLocation(ctx->gpuRemapOnlyProgram, "u_low"), 1);
    glUniform1f(ctx->gpuRemapOnlyConeOnUniform, 0.0f);

    ctx->gpuRemapOnUniform = glGetUniformLocation(ctx->gpuRemapProgram, "u_remapping");
    ctx->gpuRemapConvUniform = glGetUniformLocation(ctx->gpuRemapProgram, "u_conv");
    ctx->gpuRemapKgUniform = glGetUniformLocation(ctx->gpuRemapProgram, "u_kg");
    ctx->gpuRemapKlUniform = glGetUniformLocation(ctx->gpuRemapProgram, "u_kl");
    ctx->gpuRemapConeOnUniform = glGetUniformLocation(ctx->gpuRemapProgram, "u_coneOn");
    ctx->gpuRemapLogoOnUniform = glGetUniformLocation(ctx->gpuRemapProgram, "u_logoOn");
    glUseProgram(ctx->gpuRemapProgram);
    glUniform1i(glGetUniformLocation(ctx->gpuRemapProgram, "u_guide"), 0);
    glUniform1i(glGetUniformLocation(ctx->gpuRemapProgram, "u_norm"), 1);
    glUniform1i(glGetUniformLocation(ctx->gpuRemapProgram, "u_low"), 2);
    glUniform1i(glGetUniformLocation(ctx->gpuRemapProgram, "u_logoMask"), 3);
    glUniform1i(glGetUniformLocation(ctx->gpuRemapProgram, "u_logoTarget"), 4);
    glUniform1f(ctx->gpuRemapConeOnUniform, 0.0f);
    glUniform1f(ctx->gpuRemapLogoOnUniform, 0.0f);

    glGenBuffers(1, &ctx->gpuPostVbo);
    glBindBuffer(GL_ARRAY_BUFFER, ctx->gpuPostVbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof(VERTEX_DATA), VERTEX_DATA, GL_STATIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, 0);

    ctx->gpuRawTex = makeStageTex(w, h, GL_R32F, GL_RED, GL_FLOAT, GL_NEAREST);
    ctx->gpuLogoTex = makeStageTex(w, h, GL_R8, GL_RED, GL_UNSIGNED_BYTE, GL_NEAREST);
    if (ctx->depthLogo.weight != NULL) {
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        glBindTexture(GL_TEXTURE_2D, ctx->gpuLogoTex);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_UNSIGNED_BYTE,
                        ctx->depthLogo.weight);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    }
    ctx->gpuLogoFlatTex = makeStageTex(w, h, GL_R16F, GL_RED, GL_HALF_FLOAT, GL_LINEAR);
    for (int i = 0; i < DEPTH_PAIRS; i++) {
        ctx->gpuGuideTex[i] = makeStageTex(w, h, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, GL_NEAREST);
    }
    ctx->gpuEmaTex[0] = makeStageTex(w, h, GL_R32F, GL_RED, GL_FLOAT, GL_NEAREST);
    ctx->gpuEmaTex[1] = makeStageTex(w, h, GL_R32F, GL_RED, GL_FLOAT, GL_NEAREST);
    ctx->gpuNormTex = makeStageTex(w, h, GL_R16F, GL_RED, GL_HALF_FLOAT, GL_LINEAR);
    ctx->gpuBlurTex[0] = makeStageTex(w, h, GL_R16F, GL_RED, GL_HALF_FLOAT, GL_LINEAR);
    ctx->gpuBlurTex[1] = makeStageTex(w, h, GL_R16F, GL_RED, GL_HALF_FLOAT, GL_LINEAR);

    static const GLenum EMA_DRAW_BUFS[2] = { GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1 };
    glGenFramebuffers(2, ctx->gpuEmaFbos);
    for (int i = 0; i < 2; i++) {
        glBindFramebuffer(GL_FRAMEBUFFER, ctx->gpuEmaFbos[i]);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                               ctx->gpuEmaTex[i], 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D,
                               ctx->gpuNormTex, 0);
        glDrawBuffers(2, EMA_DRAW_BUFS);
        GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (st != GL_FRAMEBUFFER_COMPLETE) {
            LOGW("depth GPU post: EMA MRT FBO incomplete (0x%x), falling back to CPU", st);
            destroyDepthGpuPost(ctx);
            return;
        }
    }

    glGenFramebuffers(2, ctx->gpuBlurFbos);
    for (int i = 0; i < 2; i++) {
        glBindFramebuffer(GL_FRAMEBUFFER, ctx->gpuBlurFbos[i]);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                               ctx->gpuBlurTex[i], 0);
        GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (st != GL_FRAMEBUFFER_COMPLETE) {
            LOGW("depth GPU post: blur FBO incomplete (0x%x), falling back to CPU", st);
            destroyDepthGpuPost(ctx);
            return;
        }
    }

    glGenFramebuffers(1, &ctx->gpuLogoFlatFbo);
    glBindFramebuffer(GL_FRAMEBUFFER, ctx->gpuLogoFlatFbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                           ctx->gpuLogoFlatTex, 0);
    {
        GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (st != GL_FRAMEBUFFER_COMPLETE) {
            LOGW("depth GPU post: logo flat FBO incomplete (0x%x), falling back to CPU", st);
            destroyDepthGpuPost(ctx);
            return;
        }
    }

    glGenFramebuffers(DEPTH_TEX_COUNT, ctx->gpuSlotFbos);
    for (int i = 0; i < DEPTH_TEX_COUNT; i++) {
        glBindFramebuffer(GL_FRAMEBUFFER, ctx->gpuSlotFbos[i]);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                               ctx->depthTextures[i], 0);
        GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (st != GL_FRAMEBUFFER_COMPLETE) {
            LOGW("depth GPU post: slot FBO incomplete (0x%x), falling back to CPU", st);
            destroyDepthGpuPost(ctx);
            return;
        }
    }

    ctx->alignDepthSlotFbosReady = 0;
    if (ctx->alignDepthTex[0] != 0 && ctx->alignRingSlots > 0) {
        glGenFramebuffers(ctx->alignRingSlots, ctx->alignDepthSlotFbos);
        int allOk = 1;
        for (int i = 0; i < ctx->alignRingSlots; i++) {
            glBindFramebuffer(GL_FRAMEBUFFER, ctx->alignDepthSlotFbos[i]);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                                   ctx->alignDepthTex[i], 0);
            GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            if (st != GL_FRAMEBUFFER_COMPLETE) {
                LOGW("depth GPU post: align slot %d FBO incomplete (0x%x)", i, st);
                allOk = 0;
                break;
            }
        }
        if (allOk) {
            ctx->alignDepthSlotFbosReady = 1;
        }
        else {
            glDeleteFramebuffers(ctx->alignRingSlots, ctx->alignDepthSlotFbos);
            memset(ctx->alignDepthSlotFbos, 0, sizeof(ctx->alignDepthSlotFbos));
        }
    }

    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glDisable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_CULL_FACE);
    if (ctx->srgbWriteControl) {
        glDisable(GL_FRAMEBUFFER_SRGB_EXT);
    }

    ctx->gpuPostReady = 1;
    ctx->gpuEmaIndex = 0;
    ctx->gpuEmaValid = 0;
    LOGEV("depth GPU post-processing ready at %dx%d (R32F EMA + R16F 3x separable blur)", w, h);
}

static void drawStageQuad(XrCtx* ctx) {
    glBindBuffer(GL_ARRAY_BUFFER, ctx->gpuPostVbo);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 16, (const void*)0);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 16, (const void*)8);
    glEnableVertexAttribArray(1);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

// The same for the stage thread, called once from it before it touches GL
JNIEXPORT jboolean JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeBindDepthStageContext(JNIEnv* env, jobject thiz,
                                                                        jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return JNI_FALSE;
    }
    jboolean ok = bindContext(ctx, &ctx->depthStageContext, &ctx->depthStagePbuffer, "depth stage");
    if (ok == JNI_TRUE) {
        initDepthGpuPost(ctx);
    }
    return ok;
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeUnbindDepthStageContext(JNIEnv* env,
                                                                          jobject thiz,
                                                                          jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return;
    }
    // A stage thread that ended before it bound (or whose bind failed) has no
    // framebuffers of its own, and nothing current to delete them on
    if (ctx->depthStageContext != EGL_NO_CONTEXT
            && eglGetCurrentContext() == ctx->depthStageContext) {
        destroyDepthGpuPost(ctx);
    }
    unbindContext(ctx, &ctx->depthStageContext, &ctx->depthStagePbuffer);
}

// The model output averaged per texel over real time, alpha = 1 - exp(-dt /
// tau) with dt the time since the last map, so the settling time is the same
// whatever rate the model manages. It runs on the raw output, ahead of the
// range, since the range is smoothed over a history of its own and has to be
// found on the map that is drawn. Hands back the map to normalise, which is
// the model output itself when the time constant is 0.
static const float* depthTauMap(XrCtx* ctx, const float* output, int count, int64_t now,
                                int tauMs) {
    if (tauMs <= 0) {
        ctx->depthTauValid = 0;
        return output;
    }
    int seed = !ctx->depthTauValid;
    float alpha = seed ? 1.0f
                       : depthTauAlpha((float)(now - ctx->depthTauNs) / 1e9f,
                                       (float)tauMs / 1000.0f);
    depthTauBlend(ctx->depthTau, output, count, alpha, seed);
    ctx->depthTauValid = 1;
    ctx->depthTauNs = now;
    return ctx->depthTau;
}

// Normalizes a pair's model output to 0..1 and uploads it as the depth map the
// warp samples. Both models emit relative inverse depth on an arbitrary
// scale, so the range has to be found per frame. Rows flip back here.
//
// Two separate temporal filters, each a one pole over real time. The model
// output is averaged per texel ahead of everything else so raw model flicker
// does not reach the eyes, and the range is smoothed on its own so the
// mapping does not jump when the scene changes. A scene cut found on this
// map's capture starts them again instead. The guide colour rides along in
// RGB so the upsampling pass gets the exact frame the depth came from.
//
// Runs on the stage thread while the model runs the other pair, and in
// capture order, so a map from a capture taken before a cut can never land
// after the map the cut starts the averages on. It writes the next slot in
// a fixed rotation, never the one the frame loop is reading, then publishes
// it behind a fence. This used to finish instead, which stalled the thread
// until the GPU was idle and still did not promise the frame loop's context,
// a different one in the same share group, would see the result. A fence is
// something that context can wait on itself, at the point it samples the
// texture.
static void resetDepthProfWindow(XrCtx* ctx, int64_t now) {
    ctx->profWindowStartNs = now;
    ctx->profInputCount = 0;
    ctx->profInputWaitNs = 0;
    ctx->profInputConvNs = 0;
    ctx->profInputCutNs = 0;
    ctx->profPostCount = 0;
    ctx->profLogoNs = 0;
    ctx->profEmaNs = 0;
    ctx->profStatsNs = 0;
    ctx->profNormNs = 0;
    ctx->profBlurNs = 0;
    ctx->profRemapNs = 0;
    ctx->profUploadNs = 0;
    ctx->profOverlayNs = 0;
    ctx->profTotalNs = 0;
}

static void maybeLogDepthProf(XrCtx* ctx, int useGpu, int remapping, int64_t now) {
    if (ctx->profWindowStartNs == 0) {
        ctx->profWindowStartNs = now;
        return;
    }
    if (now - ctx->profWindowStartNs < DEPTH_PROF_LOG_NS || ctx->profPostCount <= 0) {
        return;
    }
    double nPost = (double)ctx->profPostCount;
    double nIn = ctx->profInputCount > 0 ? (double)ctx->profInputCount : 1.0;
    LOGI("Depth post (%s, %dx%d, remap %d, %d maps/5s): "
         "in[wait %.2f conv %.2f cut %.2f] "
         "post[total %.2f = logo %.2f ema %.2f stats %.2f norm %.2f blur %.2f remap %.2f upload %.2f ovl %.2f] ms",
         useGpu ? "GPU" : "CPU", ctx->depthTexW, ctx->depthTexH, remapping, ctx->profPostCount,
         ctx->profInputWaitNs / nIn / 1e6,
         ctx->profInputConvNs / nIn / 1e6,
         ctx->profInputCutNs / nIn / 1e6,
         ctx->profTotalNs / nPost / 1e6,
         ctx->profLogoNs / nPost / 1e6,
         ctx->profEmaNs / nPost / 1e6,
         ctx->profStatsNs / nPost / 1e6,
         ctx->profNormNs / nPost / 1e6,
         ctx->profBlurNs / nPost / 1e6,
         ctx->profRemapNs / nPost / 1e6,
         ctx->profUploadNs / nPost / 1e6,
         ctx->profOverlayNs / nPost / 1e6);
    resetDepthProfWindow(ctx, now);
}

static void updateOverlayForegroundPhi(XrCtx* ctx, const float* normBuf, int nw, int nh,
                                       DepthCropRect crop, float conv) {
    if (!ctx->localMedia) {
        return;
    }
    float sep = loadAtomicFloat(&ctx->separationEffBits, memory_order_relaxed);
    if (!(sep > 0.0f)) {
        sep = ctx->panelSeparation >= 0.0f ? ctx->panelSeparation : ctx->separationCurrent;
    }
    float fov = ctx->lastScreenFovDeg > 1.0f ? ctx->lastScreenFovDeg : 50.0f;
    uint32_t dTopBits = atomic_load_explicit(&ctx->danmakuBandTopBits, memory_order_relaxed);
    uint32_t dBotBits = atomic_load_explicit(&ctx->danmakuBandBotBits, memory_order_relaxed);
    float dmTop = 0.0f, dmBot = 0.0f;
    memcpy(&dmTop, &dTopBits, sizeof(dmTop));
    memcpy(&dmBot, &dBotBits, sizeof(dmBot));
    float phiDeg = 0.0f;
    float dmActTop = 0.0f, dmActBot = 0.0f;
    if (dmBot > dmTop + 0.001f
            && depthCropMapOverlayBand(crop, dmTop, dmBot, &dmActTop, &dmActBot)) {
        phiDeg = overlayHistogram98Percentile(normBuf, nw, nh, dmActTop, dmActBot,
                                              conv, sep, fov);
    }
    uint32_t bits = 0;
    memcpy(&bits, &phiDeg, sizeof(bits));
    atomic_store_explicit(&ctx->depthContentPhiBits, bits, memory_order_relaxed);

    // G3: also measure 98th-percentile foreground disparity inside the subtitle box
    // (0, 0 published by xr_layers.c when SUBTITLE_POS_BELOW/fallbackAbove = zero picture overlap).
    uint32_t sTopBits = atomic_load_explicit(&ctx->subtitleBandTopBits, memory_order_relaxed);
    uint32_t sBotBits = atomic_load_explicit(&ctx->subtitleBandBotBits, memory_order_relaxed);
    float subTop = 0.0f, subBot = 0.0f;
    memcpy(&subTop, &sTopBits, sizeof(subTop));
    memcpy(&subBot, &sBotBits, sizeof(subBot));
    float subPhiDeg = 0.0f;
    float subActTop = 0.0f, subActBot = 0.0f;
    if (subBot > subTop + 0.001f
            && depthCropMapOverlayBand(crop, subTop, subBot, &subActTop, &subActBot)) {
        subPhiDeg = overlayHistogram98Percentile(normBuf, nw, nh, subActTop, subActBot,
                                                 conv, sep, fov);
    }
    uint32_t subBits = 0;
    memcpy(&subBits, &subPhiDeg, sizeof(subBits));
    atomic_store_explicit(&ctx->subtitleContentPhiBits, subBits, memory_order_relaxed);
    // S3: increment sequence with release order so subtitleDepthStep samples once per depth map
    atomic_fetch_add_explicit(&ctx->subtitleContentPhiSeq, 1, memory_order_release);
}

static void updateOverlayForegroundPhiRaw(XrCtx* ctx, const float* rawTopDown, int w, int h,
                                          DepthCropRect crop, float fallbackLo, float rangeLo,
                                          float rangeScale, float gamma, float conv) {
    if (!ctx->localMedia) {
        return;
    }
    float sep = loadAtomicFloat(&ctx->separationEffBits, memory_order_relaxed);
    if (!(sep > 0.0f)) {
        sep = ctx->panelSeparation >= 0.0f ? ctx->panelSeparation : ctx->separationCurrent;
    }
    float fov = ctx->lastScreenFovDeg > 1.0f ? ctx->lastScreenFovDeg : 50.0f;
    uint32_t dTopBits = atomic_load_explicit(&ctx->danmakuBandTopBits, memory_order_relaxed);
    uint32_t dBotBits = atomic_load_explicit(&ctx->danmakuBandBotBits, memory_order_relaxed);
    float dmTop = 0.0f, dmBot = 0.0f;
    memcpy(&dmTop, &dTopBits, sizeof(dmTop));
    memcpy(&dmBot, &dBotBits, sizeof(dmBot));
    float phiDeg = 0.0f;
    float dmActTop = 0.0f, dmActBot = 0.0f;
    if (dmBot > dmTop + 0.001f
            && depthCropMapOverlayBand(crop, dmTop, dmBot, &dmActTop, &dmActBot)) {
        phiDeg = overlayHistogram98PercentileRawTopDown(rawTopDown, w, h, dmActTop, dmActBot,
                                                        fallbackLo, rangeLo, rangeScale, gamma,
                                                        conv, sep, fov);
    }
    uint32_t bits = 0;
    memcpy(&bits, &phiDeg, sizeof(bits));
    atomic_store_explicit(&ctx->depthContentPhiBits, bits, memory_order_relaxed);

    uint32_t sTopBits = atomic_load_explicit(&ctx->subtitleBandTopBits, memory_order_relaxed);
    uint32_t sBotBits = atomic_load_explicit(&ctx->subtitleBandBotBits, memory_order_relaxed);
    float subTop = 0.0f, subBot = 0.0f;
    memcpy(&subTop, &sTopBits, sizeof(subTop));
    memcpy(&subBot, &sBotBits, sizeof(subBot));
    float subPhiDeg = 0.0f;
    float subActTop = 0.0f, subActBot = 0.0f;
    if (subBot > subTop + 0.001f
            && depthCropMapOverlayBand(crop, subTop, subBot, &subActTop, &subActBot)) {
        subPhiDeg = overlayHistogram98PercentileRawTopDown(rawTopDown, w, h, subActTop, subActBot,
                                                           fallbackLo, rangeLo, rangeScale, gamma,
                                                           conv, sep, fov);
    }
    uint32_t subBits = 0;
    memcpy(&subBits, &subPhiDeg, sizeof(subBits));
    atomic_store_explicit(&ctx->subtitleContentPhiBits, subBits, memory_order_relaxed);
    atomic_fetch_add_explicit(&ctx->subtitleContentPhiSeq, 1, memory_order_release);
}

JNIEXPORT jlong JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeUploadDepth(JNIEnv* env, jobject thiz,
                                                              jlong handle, jint pair) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || !pairOk(pair) || ctx->modelOutput[pair] == NULL) {
        return 0;
    }
    const int w = ctx->depthTexW;
    const int h = ctx->depthTexH;
    int64_t startNs = nowNs();

    int alignSlot = ctx->pairAlignSlot[pair];
    uint64_t alignSeq = ctx->pairAlignSeq[pair];
    int isAligned = (alignSlot >= 0 && alignSlot < ctx->alignRingSlots
            && ctx->alignDepthTex[alignSlot] != 0);
    if (isAligned) {
        // Live gated ring: a newer frame took this slot while the map was made.
        // It goes up as the plain map instead, never over the newer frame's.
        uint64_t owner = atomic_load_explicit(&ctx->alignSlotOwnerSeq[alignSlot],
                                              memory_order_acquire);
        if (owner != 0 && owner != alignSeq) {
            isAligned = 0;
        }
    }
    int wantGpu = ctx->localMedia && ctx->gpuPostReady && ctx->pairHasGuideTex[pair]
            && (!isAligned || ctx->alignDepthSlotFbosReady)
            && atomic_load_explicit(&ctx->depthGpuPostEnabled, memory_order_relaxed);

    // Whatever the cut check found on this map's capture, or on an earlier
    // one whose model run made no map. In aligned mode, use look-ahead cut
    // resolution so the very first frame of a new shot resets both temporal
    // filters (and a 1-frame flash restores the saved range EMA).
    int carryResets = depthResetsTake(&ctx->depthResets, pair);
    int resets;
    if (isAligned) {
        int ownResets = depthCutResets(ctx->pairCutFlags[pair]);
        int droppedCarry = carryResets & ~ownResets;
        resets = droppedCarry | depthAlignCutResolve(&ctx->alignCutState, 1,
                                                     ctx->pairCutFlags[pair],
                                                     ctx->pairReturnedToBefore[pair],
                                                     &ctx->depthRange);
    }
    else {
        depthAlignCutReset(&ctx->alignCutState);
        resets = carryResets;
    }
    int activeTauMs = depthAlignActiveTauMs(isAligned, ctx->depthTauMs, ctx->depthTauAlignedMs);
    DepthCropRect crop = ctx->localMedia ? ctx->pairCrop[pair] : depthCropFull();
    DepthCropRect prevCrop = crop;
    int cropChanged = 0;
    if (!ctx->lastUploadedCropValid) {
        ctx->lastUploadedCrop = crop;
        ctx->lastUploadedCropValid = 1;
    }
    else if (!depthCropEqual(crop, ctx->lastUploadedCrop)) {
        // Active crop rectangle changed: remap previous EMA state into the new
        // rectangle and keep DepthRange continuous (no hard reset pop).
        prevCrop = ctx->lastUploadedCrop;
        ctx->lastUploadedCrop = crop;
        cropChanged = 1;
    }
    if (ctx->profPathValid && wantGpu != ctx->lastPostWasGpu) {
        // Switched CPU <-> GPU live via debug.dreama.depth.gpupost: re-seed
        // temporal state and start a clean 5 s timing window for the new path.
        resets |= (DEPTH_RESET_TEXEL | DEPTH_RESET_RANGE);
        resetDepthProfWindow(ctx, startNs);
    }
    ctx->lastPostWasGpu = wantGpu;
    ctx->profPathValid = 1;

    if (resets & DEPTH_RESET_TEXEL) {
        ctx->depthTauValid = 0;
        ctx->gpuEmaValid = 0;
    }
    if (resets & DEPTH_RESET_RANGE) {
        ctx->depthRange.valid = 0;
    }

    float kg = ctx->depthGlobal;
    float kl = ctx->depthLocal;
    float userConv = loadAtomicFloat(&ctx->userConvergenceBits, memory_order_relaxed);
    float convOverride = loadAtomicFloat(&ctx->convergenceOverrideBits, memory_order_relaxed);
    int autoConvOn = (convOverride < 0.0f)
            && (atomic_load_explicit(&ctx->depthAutoConvEnabled, memory_order_relaxed) != 0);
    float fixedConv = (convOverride >= 0.0f) ? convOverride : userConv;
    int gammaPct = atomic_load_explicit(&ctx->depthGammaPct, memory_order_relaxed);
    if (gammaPct < DEPTH_GAMMA_MIN_PCT) gammaPct = DEPTH_GAMMA_MIN_PCT;
    if (gammaPct > DEPTH_GAMMA_MAX_PCT) gammaPct = DEPTH_GAMMA_MAX_PCT;
    float gamma = (float)gammaPct * 0.01f;
    int coneOn = atomic_load_explicit(&ctx->depthConeEnabled, memory_order_relaxed) != 0;
    int logoEnabled = atomic_load_explicit(&ctx->depthLogoMaskEnabled, memory_order_relaxed) != 0;
    int paused = atomic_load_explicit(&ctx->depthPlaybackPaused, memory_order_relaxed) != 0;
    int remapping = kg < 0.995f || kg > 1.005f || kl < 0.995f || kl > 1.005f;
    int rx = DEPTH_LOWPASS_RADIUS * w / DEPTH_TEX_SIZE_DEFAULT;
    int ry = DEPTH_LOWPASS_RADIUS * h / DEPTH_TEX_SIZE_DEFAULT;
    int writeIndex = ctx->depthWriteIndex;

    // Static overlay (channel logo) detector runs once per map on the stage thread
    // in active-picture coordinates; resets on seek, alignment reset, or source change.
    int64_t tLogo0 = startNs;
    uint32_t newVidSeq = atomic_load_explicit(&ctx->depthNewVideoSeq, memory_order_acquire);
    uint32_t resetSeq = atomic_load_explicit(&ctx->depthAlignResetSeq, memory_order_acquire);
    uint32_t seekSeq = atomic_load_explicit(&ctx->depthSeekSeq, memory_order_acquire);
    int seqReset = (newVidSeq != ctx->depthLogoNewVideoSeen
            || resetSeq != ctx->depthLogoAlignResetSeen
            || seekSeq != ctx->depthLogoSeekSeen);
    if (seqReset) {
        ctx->depthLogoNewVideoSeen = newVidSeq;
        ctx->depthLogoAlignResetSeen = resetSeq;
        ctx->depthLogoSeekSeen = seekSeq;
        depthLogoReset(&ctx->depthLogo);
        ctx->depthLogoNs = startNs;
    }
    // Monotonic snap counter tied to range-resetting cuts and to the captured
    // frame's own seek/new-video/align-reset generation (not live global seq,
    // so an in-flight pre-seek frame cannot steal the post-seek snap).
    uint64_t convSnapSeq = depthAutoConvSnapTrackerStep(
            &ctx->depthStageSnapTracker,
            (resets & DEPTH_RESET_RANGE) != 0,
            ctx->pairSeekSeq[pair],
            ctx->pairNewVideoSeq[pair],
            ctx->pairAlignResetSeq[pair]);
    if (logoEnabled && cropChanged && ctx->depthLogo.seeded) {
        depthLogoRemapCrop(&ctx->depthLogo, ctx->depthScratch, prevCrop, crop);
    }
    float logoDtSec = ctx->depthLogoNs > 0 ? (float)(startNs - ctx->depthLogoNs) / 1e9f : 0.0f;
    ctx->depthLogoNs = startNs;
    int logoNonZero = depthLogoStep(&ctx->depthLogo, ctx->pairLuma[pair],
                                    logoDtSec, logoEnabled, paused);
    int64_t tLogo1 = nowNs();

    if (wantGpu) {
        // 1) CPU subsampled stride-4 EMA + 2/98 percentile + range EMA (~0.06 ms,
        //    zero GPU readback stall, exact match to per-texel EMA distribution).
        int64_t tStats0 = tLogo1;
        int tauMs = activeTauMs;
        int seed = tauMs <= 0 || !ctx->gpuEmaValid;
        float alpha = seed ? 1.0f
                           : depthTauAlpha((float)(startNs - ctx->depthTauNs) / 1e9f,
                                           (float)tauMs / 1000.0f);
        ctx->depthTauNs = startNs;

        int sw = 0, sh = 0;
        depthSubsampleRaw(ctx->modelOutput[pair], w, h, DEPTH_STATS_STRIDE,
                          ctx->depthSubRaw, &sw, &sh);
        int subCount = sw * sh;
        if (cropChanged && !seed) {
            depthTauRemap(ctx->depthSubTau, ctx->depthSubNorm, sw, sh, 0, prevCrop, crop);
        }
        depthTauBlend(ctx->depthSubTau, ctx->depthSubRaw, subCount, alpha, seed);
        float lo, hi;
        robustRange(ctx->depthSubTau, subCount, &lo, &hi);
        depthRangeStep(&ctx->depthRange, lo, hi, (float)(startNs - ctx->rangeNs) / 1e9f,
                       (float)ctx->rangeTauMs / 1000.0f);
        ctx->rangeNs = startNs;
        const float rangeLo = ctx->depthRange.lo;
        const float rangeScale = depthRangeScale(&ctx->depthRange);

        // Subject-anchored auto-convergence: map the stride-4 stats grid through
        // the exact same normalise + compressive curve as the picture (top-down
        // active-picture coordinates) and take the Gaussian-weighted 85th pct.
        for (int i = 0; i < subCount; i++) {
            float nv = (depthRead(ctx->depthSubTau[i], lo) - rangeLo) * rangeScale;
            if (nv < 0.0f) nv = 0.0f;
            if (nv > 1.0f) nv = 1.0f;
            ctx->depthSubNorm[i] = depthApplyGamma(nv, gamma);
        }
        float subjectPct = depthAutoConvSubjectPct(ctx->depthSubNorm, sw, sh);
        float subjectBase = depthAutoConvBaseTarget(subjectPct);
        float mapTargetConv = depthAutoConvApplyBias(subjectBase, userConv);
        float remapConv = autoConvOn ? mapTargetConv : fixedConv;
        int64_t tStats1 = nowNs();

        // 2) GPU Pass 1: upload raw R32F output and run MRT EMA + Y-flip + normalise + gamma
        int prevIdx = ctx->gpuEmaIndex;
        int nextIdx = 1 - prevIdx;
        glViewport(0, 0, w, h);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, ctx->gpuRawTex);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_FLOAT, ctx->modelOutput[pair]);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, ctx->gpuEmaTex[prevIdx]);

        glBindFramebuffer(GL_FRAMEBUFFER, ctx->gpuEmaFbos[nextIdx]);
        glUseProgram(ctx->gpuEmaNormProgram);
        glUniform1f(ctx->gpuEmaAlphaUniform, alpha);
        glUniform1f(ctx->gpuEmaSeedUniform, seed ? 1.0f : 0.0f);
        glUniform1f(ctx->gpuEmaFallbackLoUniform, lo);
        glUniform1f(ctx->gpuEmaRangeLoUniform, rangeLo);
        glUniform1f(ctx->gpuEmaRangeScaleUniform, rangeScale);
        glUniform1f(ctx->gpuEmaGammaUniform, gamma);
        glUniform4f(ctx->gpuEmaPrevCropUniform, prevCrop.x0, prevCrop.y0, prevCrop.w, prevCrop.h);
        glUniform4f(ctx->gpuEmaCurCropUniform, crop.x0, crop.y0, crop.w, crop.h);
        glUniform1f(ctx->gpuEmaCropChangedUniform, (cropChanged && !seed) ? 1.0f : 0.0f);
        drawStageQuad(ctx);
        ctx->gpuEmaIndex = nextIdx;
        ctx->gpuEmaValid = tauMs > 0 ? 1 : 0;
        int64_t tEma1 = nowNs();

        // 3) GPU Passes 2..7: 3x separable paired-bilinear box blur (ping-pong R16F)
        const float stepX = 1.0f / (float)w;
        const float stepY = 1.0f / (float)h;
        if (remapping) {
            glUseProgram(ctx->gpuBlurProgram);
            glActiveTexture(GL_TEXTURE0);
            for (int iter = 0; iter < 3; iter++) {
                // Horizontal pass into gpuBlurFbos[0]
                glBindFramebuffer(GL_FRAMEBUFFER, ctx->gpuBlurFbos[0]);
                glBindTexture(GL_TEXTURE_2D, iter == 0 ? ctx->gpuNormTex : ctx->gpuBlurTex[1]);
                glUniform2f(ctx->gpuBlurStepUniform, stepX, 0.0f);
                glUniform1i(ctx->gpuBlurRadiusUniform, rx);
                drawStageQuad(ctx);

                // Vertical pass into gpuBlurFbos[1]
                glBindFramebuffer(GL_FRAMEBUFFER, ctx->gpuBlurFbos[1]);
                glBindTexture(GL_TEXTURE_2D, ctx->gpuBlurTex[0]);
                glUniform2f(ctx->gpuBlurStepUniform, 0.0f, stepY);
                glUniform1i(ctx->gpuBlurRadiusUniform, ry);
                drawStageQuad(ctx);
            }
        }
        int64_t tBlur1 = nowNs();

        // 4) When logo mask is active, compute the 33x17 (rx=16, ry=8) separable
        //    wide low-pass of the remapped (+ optional cone) depth into
        //    gpuLogoFlatTex and upload the non-zero R8 mask. Skipped entirely
        //    (including zero R8 upload) whenever the mask is all zero.
        if (logoNonZero) {
            GLuint flatSrcTex = ctx->gpuNormTex;
            if (remapping || coneOn) {
                glBindFramebuffer(GL_FRAMEBUFFER, ctx->gpuLogoFlatFbo);
                glUseProgram(ctx->gpuRemapOnlyProgram);
                glActiveTexture(GL_TEXTURE0);
                glBindTexture(GL_TEXTURE_2D, ctx->gpuNormTex);
                glActiveTexture(GL_TEXTURE1);
                glBindTexture(GL_TEXTURE_2D, ctx->gpuBlurTex[1]);
                glUniform1f(ctx->gpuRemapOnlyOnUniform, remapping ? 1.0f : 0.0f);
                glUniform1f(ctx->gpuRemapOnlyConvUniform, remapConv);
                glUniform1f(ctx->gpuRemapOnlyKgUniform, kg);
                glUniform1f(ctx->gpuRemapOnlyKlUniform, kl);
                glUniform1f(ctx->gpuRemapOnlyConeOnUniform, coneOn ? 1.0f : 0.0f);
                drawStageQuad(ctx);
                flatSrcTex = ctx->gpuLogoFlatTex;
            }
            glUseProgram(ctx->gpuBlurProgram);
            glActiveTexture(GL_TEXTURE0);
            glBindFramebuffer(GL_FRAMEBUFFER, ctx->gpuBlurFbos[0]);
            glBindTexture(GL_TEXTURE_2D, flatSrcTex);
            glUniform2f(ctx->gpuBlurStepUniform, stepX, 0.0f);
            glUniform1i(ctx->gpuBlurRadiusUniform, DEPTH_LOGO_FLAT_RX);
            drawStageQuad(ctx);

            glBindFramebuffer(GL_FRAMEBUFFER, ctx->gpuLogoFlatFbo);
            glBindTexture(GL_TEXTURE_2D, ctx->gpuBlurTex[0]);
            glUniform2f(ctx->gpuBlurStepUniform, 0.0f, stepY);
            glUniform1i(ctx->gpuBlurRadiusUniform, DEPTH_LOGO_FLAT_RY);
            drawStageQuad(ctx);

            if (ctx->gpuLogoTex != 0 && ctx->depthLogo.weight != NULL) {
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
                glActiveTexture(GL_TEXTURE3);
                glBindTexture(GL_TEXTURE_2D, ctx->gpuLogoTex);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_UNSIGNED_BYTE,
                                ctx->depthLogo.weight);
                glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            }
        }
        glBindFramebuffer(GL_FRAMEBUFFER,
                          isAligned ? ctx->alignDepthSlotFbos[alignSlot]
                                    : ctx->gpuSlotFbos[writeIndex]);
        glUseProgram(ctx->gpuRemapProgram);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, ctx->gpuGuideTex[pair]);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, ctx->gpuNormTex);
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_2D, ctx->gpuBlurTex[1]);
        glActiveTexture(GL_TEXTURE3);
        glBindTexture(GL_TEXTURE_2D, ctx->gpuLogoTex);
        glActiveTexture(GL_TEXTURE4);
        glBindTexture(GL_TEXTURE_2D, ctx->gpuLogoFlatTex);
        glUniform1f(ctx->gpuRemapOnUniform, remapping ? 1.0f : 0.0f);
        glUniform1f(ctx->gpuRemapConvUniform, remapConv);
        glUniform1f(ctx->gpuRemapKgUniform, kg);
        glUniform1f(ctx->gpuRemapKlUniform, kl);
        glUniform1f(ctx->gpuRemapConeOnUniform, coneOn ? 1.0f : 0.0f);
        glUniform1f(ctx->gpuRemapLogoOnUniform, logoNonZero ? 1.0f : 0.0f);
        drawStageQuad(ctx);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
        int64_t tRemap1 = nowNs();

        uint64_t mapSeq = ++ctx->depthStageMapSeq;
        if (isAligned) {
            if (ctx->alignDepthFences[alignSlot] != NULL) {
                glDeleteSync(ctx->alignDepthFences[alignSlot]);
            }
            GLsync fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            glFlush();
            ctx->alignDepthFences[alignSlot] = fence;
            ctx->alignDepthCrop[alignSlot] = crop;
            ctx->alignDepthIsCut[alignSlot] = (ctx->pairCutFlags[pair] & DEPTH_CUT_JUMP) != 0;
            ctx->alignDepthConv[alignSlot] = subjectBase;
            ctx->alignDepthConvSnapSeq[alignSlot] = convSnapSeq;
            ctx->alignDepthMapSeq[alignSlot] = mapSeq;
            atomic_store_explicit(&ctx->alignDepthSeq[alignSlot], alignSeq, memory_order_release);
        }
        else {
            if (ctx->depthFences[writeIndex] != NULL) {
                glDeleteSync(ctx->depthFences[writeIndex]);
            }
            GLsync fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            glFlush();
            ctx->depthFences[writeIndex] = fence;
            ctx->depthSlotCrop[writeIndex] = crop;
            ctx->depthSlotConv[writeIndex] = subjectBase;
            ctx->depthSlotConvSnapSeq[writeIndex] = convSnapSeq;
            ctx->depthSlotMapSeq[writeIndex] = mapSeq;
            atomic_store_explicit(&ctx->depthStagedIndex, writeIndex, memory_order_release);
        }
        atomic_store_explicit(&ctx->depthLastPair, pair, memory_order_relaxed);
        atomic_fetch_add_explicit(&ctx->depthMapsStaged, 1, memory_order_relaxed);
        int64_t tUpload1 = nowNs();

        // Overlay foreground histogram at full w x h sampling density, using the
        // render thread's single published per-frame convergence value.
        float overlayConv = atomic_load_explicit(&ctx->activeConvergencePublished,
                                                 memory_order_acquire)
                ? loadAtomicFloat(&ctx->activeConvergenceBits, memory_order_acquire)
                : remapConv;
        updateOverlayForegroundPhiRaw(ctx, ctx->modelOutput[pair], w, h, crop,
                                      lo, rangeLo, rangeScale, gamma, overlayConv);
        int64_t endNs = nowNs();

        if (!isAligned) {
            ctx->depthWriteIndex = (writeIndex + 1) % DEPTH_TEX_COUNT;
        }
        ctx->profPostCount++;
        ctx->profLogoNs += (tLogo1 - tLogo0);
        ctx->profStatsNs += (tStats1 - tStats0);
        ctx->profEmaNs += (tEma1 - tStats1);
        ctx->profBlurNs += (tBlur1 - tEma1);
        ctx->profRemapNs += (tRemap1 - tBlur1);
        ctx->profUploadNs += (tUpload1 - tRemap1) + ctx->pairGuideUploadNs[pair];
        ctx->profOverlayNs += (endNs - tUpload1);
        ctx->profTotalNs += (endNs - startNs);
        maybeLogDepthProf(ctx, 1, remapping, endNs);
        return endNs - startNs;
    }

    // Legacy CPU post-processing path (used when debug.dreama.depth.gpupost=0,
    // on PC streaming !localMedia, or when GL_EXT_color_buffer_float is absent).
    int64_t tEma0 = tLogo1;
    if (cropChanged && ctx->depthTauValid && activeTauMs > 0) {
        depthTauRemap(ctx->depthTau, ctx->depthScratch, w, h, 0, prevCrop, crop);
    }
    const float* raw = depthTauMap(ctx, ctx->modelOutput[pair], w * h, startNs, activeTauMs);
    int64_t tEma1 = nowNs();

    float lo, hi;
    robustRange(raw, w * h, &lo, &hi);
    depthRangeStep(&ctx->depthRange, lo, hi, (float)(startNs - ctx->rangeNs) / 1e9f,
                   (float)ctx->rangeTauMs / 1000.0f);
    ctx->rangeNs = startNs;
    const float rangeLo = ctx->depthRange.lo;
    const float scale = depthRangeScale(&ctx->depthRange);

    int sw = 0, sh = 0;
    depthSubsampleRaw(raw, w, h, DEPTH_STATS_STRIDE, ctx->depthSubRaw, &sw, &sh);
    int subCount = sw * sh;
    for (int i = 0; i < subCount; i++) {
        float nv = (depthRead(ctx->depthSubRaw[i], lo) - rangeLo) * scale;
        if (nv < 0.0f) nv = 0.0f;
        if (nv > 1.0f) nv = 1.0f;
        ctx->depthSubNorm[i] = depthApplyGamma(nv, gamma);
    }
    float subjectPct = depthAutoConvSubjectPct(ctx->depthSubNorm, sw, sh);
    float subjectBase = depthAutoConvBaseTarget(subjectPct);
    float mapTargetConv = depthAutoConvApplyBias(subjectBase, userConv);
    float remapConv = autoConvOn ? mapTargetConv : fixedConv;
    int64_t tStats1 = nowNs();

    for (int y = 0; y < h; y++) {
        const float* src = raw + (size_t)(h - 1 - y) * w;
        float* norm = ctx->depthNorm + (size_t)y * w;
        for (int x = 0; x < w; x++) {
            // A NaN, from the model or from a texel of the average nothing
            // finite has reached yet, would otherwise sail through the clamps
            // below
            float v = (depthRead(src[x], lo) - rangeLo) * scale;
            if (v < 0.0f) v = 0.0f;
            if (v > 1.0f) v = 1.0f;
            norm[x] = depthApplyGamma(v, gamma);
        }
    }
    int64_t tNorm1 = nowNs();

    // The low pass is only needed to split the map into overall shape and
    // local detail, so skip it when the remap is doing nothing. It costs
    // about 10 ms on this thread, which is latency the depth map cannot
    // afford for an effect measured to be invisible.
    if (remapping) {
        // Scaled with the map on each axis, so the split covers the same part
        // of the picture at any size
        lowPass(ctx->depthNorm, ctx->depthLow, ctx->depthScratch, ctx->depthColSums, w, h,
                rx, ry);
    }
    int64_t tBlur1 = nowNs();

    const uint8_t* logoWeights = logoNonZero ? ctx->depthLogo.weight : NULL;
    if (coneOn) {
        // Stage remapped depth into depthLow (safe because depthLow is read per-texel
        // once and overwritten), then run horizontal cone into depthScratch.
        const float* coneSrc = ctx->depthNorm;
        if (remapping) {
            for (int i = 0; i < w * h; i++) {
                float v = remapConv + kg * (ctx->depthLow[i] - remapConv)
                        + kl * (ctx->depthNorm[i] - ctx->depthLow[i]);
                if (v < 0.0f) v = 0.0f;
                if (v > 1.0f) v = 1.0f;
                ctx->depthLow[i] = v;
            }
            coneSrc = ctx->depthLow;
        }
        depthConeH(coneSrc, ctx->depthScratch, w, h, DEPTH_CONE_RADIUS, DEPTH_CONE_SLOPE);
        if (logoWeights != NULL) {
            // depthLow is free after depthConeH; use it as scratch without aliasing depthScratch.
            depthBoxBlur(ctx->depthScratch, ctx->depthLogoFlat, ctx->depthLow,
                         ctx->depthColSums, w, h, DEPTH_LOGO_FLAT_RX, DEPTH_LOGO_FLAT_RY);
        }
        for (int y = 0; y < h; y++) {
            const float* guide = ctx->modelInput[pair] + (size_t)(h - 1 - y) * w * 3;
            const float* coned = ctx->depthScratch + (size_t)y * w;
            const float* flat = logoWeights != NULL ? (ctx->depthLogoFlat + (size_t)y * w) : NULL;
            const uint8_t* lw = logoWeights != NULL ? (logoWeights + (size_t)y * w) : NULL;
            unsigned char* dst = ctx->depthUploadBuf + (size_t)y * w * 4;
            for (int x = 0; x < w; x++) {
                float v = coned[x];
                if (lw != NULL) {
                    float wLogo = (float)lw[x] * (1.0f / 255.0f);
                    v = v + (flat[x] - v) * wLogo;
                }
                dst[x * 4 + 0] = (unsigned char)(guide[x * 3 + 0] * 255.0f + 0.5f);
                dst[x * 4 + 1] = (unsigned char)(guide[x * 3 + 1] * 255.0f + 0.5f);
                dst[x * 4 + 2] = (unsigned char)(guide[x * 3 + 2] * 255.0f + 0.5f);
                dst[x * 4 + 3] = (unsigned char)(v * 255.0f + 0.5f);
            }
        }
    }
    else if (logoWeights != NULL) {
        // Materialize remapped depth (if remapping, overwrite depthLow in-place;
        // otherwise read depthNorm directly, leaving depthNorm intact for overlays).
        const float* flatSrc = ctx->depthNorm;
        if (remapping) {
            for (int i = 0; i < w * h; i++) {
                float v = remapConv + kg * (ctx->depthLow[i] - remapConv)
                        + kl * (ctx->depthNorm[i] - ctx->depthLow[i]);
                if (v < 0.0f) v = 0.0f;
                if (v > 1.0f) v = 1.0f;
                ctx->depthLow[i] = v;
            }
            flatSrc = ctx->depthLow;
        }
        depthBoxBlur(flatSrc, ctx->depthLogoFlat, ctx->depthScratch,
                     ctx->depthColSums, w, h, DEPTH_LOGO_FLAT_RX, DEPTH_LOGO_FLAT_RY);
        for (int y = 0; y < h; y++) {
            const float* guide = ctx->modelInput[pair] + (size_t)(h - 1 - y) * w * 3;
            const float* srcRow = flatSrc + (size_t)y * w;
            const float* flat = ctx->depthLogoFlat + (size_t)y * w;
            const uint8_t* lw = logoWeights + (size_t)y * w;
            unsigned char* dst = ctx->depthUploadBuf + (size_t)y * w * 4;
            for (int x = 0; x < w; x++) {
                float v = srcRow[x];
                float wLogo = (float)lw[x] * (1.0f / 255.0f);
                v = v + (flat[x] - v) * wLogo;
                dst[x * 4 + 0] = (unsigned char)(guide[x * 3 + 0] * 255.0f + 0.5f);
                dst[x * 4 + 1] = (unsigned char)(guide[x * 3 + 1] * 255.0f + 0.5f);
                dst[x * 4 + 2] = (unsigned char)(guide[x * 3 + 2] * 255.0f + 0.5f);
                dst[x * 4 + 3] = (unsigned char)(v * 255.0f + 0.5f);
            }
        }
    }
    else {
        for (int y = 0; y < h; y++) {
            const float* guide = ctx->modelInput[pair] + (size_t)(h - 1 - y) * w * 3;
            const float* norm = ctx->depthNorm + (size_t)y * w;
            const float* low = ctx->depthLow + (size_t)y * w;
            unsigned char* dst = ctx->depthUploadBuf + (size_t)y * w * 4;
            for (int x = 0; x < w; x++) {
                float v = remapping
                        ? remapConv + kg * (low[x] - remapConv) + kl * (norm[x] - low[x])
                        : norm[x];
                if (v < 0.0f) v = 0.0f;
                if (v > 1.0f) v = 1.0f;

                dst[x * 4 + 0] = (unsigned char)(guide[x * 3 + 0] * 255.0f + 0.5f);
                dst[x * 4 + 1] = (unsigned char)(guide[x * 3 + 1] * 255.0f + 0.5f);
                dst[x * 4 + 2] = (unsigned char)(guide[x * 3 + 2] * 255.0f + 0.5f);
                dst[x * 4 + 3] = (unsigned char)(v * 255.0f + 0.5f);
            }
        }
    }
    int64_t tRemap1 = nowNs();

    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D,
                  isAligned ? ctx->alignDepthTex[alignSlot] : ctx->depthTextures[writeIndex]);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, ctx->depthUploadBuf);

    uint64_t mapSeq = ++ctx->depthStageMapSeq;
    if (isAligned) {
        if (ctx->alignDepthFences[alignSlot] != NULL) {
            glDeleteSync(ctx->alignDepthFences[alignSlot]);
        }
        GLsync fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        glFlush();
        ctx->alignDepthFences[alignSlot] = fence;
        ctx->alignDepthCrop[alignSlot] = crop;
        ctx->alignDepthIsCut[alignSlot] = (ctx->pairCutFlags[pair] & DEPTH_CUT_JUMP) != 0;
        ctx->alignDepthConv[alignSlot] = subjectBase;
        ctx->alignDepthConvSnapSeq[alignSlot] = convSnapSeq;
        ctx->alignDepthMapSeq[alignSlot] = mapSeq;
        atomic_store_explicit(&ctx->alignDepthSeq[alignSlot], alignSeq, memory_order_release);
    }
    else {
        if (ctx->depthFences[writeIndex] != NULL) {
            // The frame loop normally takes a slot's fence the frame after it is
            // published, so a live one here means it never got that far. Not a
            // rare path: frames are only rendered while the runtime asks for
            // them, while captures follow every decoded frame, so a headset off
            // the head publishes slots nothing adopts for as long as it lasts.
            glDeleteSync(ctx->depthFences[writeIndex]);
        }

        // Fence before flush, for the same reason as in the capture: a fence left
        // unflushed in this queue is one the frame loop may never see satisfied
        GLsync fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        glFlush();
        ctx->depthFences[writeIndex] = fence;
        ctx->depthSlotCrop[writeIndex] = crop;
        ctx->depthSlotConv[writeIndex] = subjectBase;
        ctx->depthSlotConvSnapSeq[writeIndex] = convSnapSeq;
        ctx->depthSlotMapSeq[writeIndex] = mapSeq;

        // Index, crop rect, convergence target and fence go out together under one
        // release store, so the frame loop never sees the new index without its metadata.
        atomic_store_explicit(&ctx->depthStagedIndex, writeIndex, memory_order_release);
    }
    atomic_store_explicit(&ctx->depthLastPair, pair, memory_order_relaxed);
    // Counted for the splash, which waits for the first
    atomic_fetch_add_explicit(&ctx->depthMapsStaged, 1, memory_order_relaxed);
    int64_t tUpload1 = nowNs();

    float overlayConv = atomic_load_explicit(&ctx->activeConvergencePublished,
                                             memory_order_acquire)
            ? loadAtomicFloat(&ctx->activeConvergenceBits, memory_order_acquire)
            : remapConv;
    updateOverlayForegroundPhi(ctx, ctx->depthNorm, w, h, crop, overlayConv);
    int64_t endNs = nowNs();

    // Always the next slot in the rotation, never a function of where the
    // frame loop currently is, which is what keeps this from landing on a slot
    // it could still have a draw in flight against
    if (!isAligned) {
        ctx->depthWriteIndex = (writeIndex + 1) % DEPTH_TEX_COUNT;
    }

    ctx->profPostCount++;
    ctx->profLogoNs += (tLogo1 - tLogo0);
    ctx->profEmaNs += (tEma1 - tEma0);
    ctx->profStatsNs += (tStats1 - tEma1);
    ctx->profNormNs += (tNorm1 - tStats1);
    ctx->profBlurNs += (tBlur1 - tNorm1);
    ctx->profRemapNs += (tRemap1 - tBlur1);
    ctx->profUploadNs += (tUpload1 - tRemap1);
    ctx->profOverlayNs += (endNs - tUpload1);
    ctx->profTotalNs += (endNs - startNs);
    maybeLogDepthProf(ctx, 0, remapping, endNs);
    return endNs - startNs;
}

// A capture that made no map, its readback unmappable or its model run
// failed, in its turn among the maps. Whatever its cut check found goes to
// the next map made.
JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeDropDepth(JNIEnv* env, jobject thiz,
                                                            jlong handle, jint pair) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || !pairOk(pair)) {
        return;
    }
    int alignSlot = ctx->pairAlignSlot[pair];
    uint64_t alignSeq = ctx->pairAlignSeq[pair];
    uint64_t owner = (alignSlot >= 0 && alignSlot < DEPTH_ALIGN_RING_SLOTS)
            ? atomic_load_explicit(&ctx->alignSlotOwnerSeq[alignSlot], memory_order_acquire) : 0;
    if (alignSlot >= 0 && alignSlot < ctx->alignRingSlots && alignSeq > 0
            && (owner == 0 || owner == alignSeq)) {
        // High bit marks the slot skipped/failed so the render thread does not
        // wait on it and cleanly falls back on its deadline.
        atomic_store_explicit(&ctx->alignDepthSeq[alignSlot],
                              alignSeq | (1ULL << 63), memory_order_release);
    }
    depthResetsDrop(&ctx->depthResets, pair);
}

// Signals that a new video item started in this session so the black-bar crop
// resets to full frame and adopts the new video's bars immediately. Any thread.
JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeNotifyNewVideo(JNIEnv* env, jobject thiz,
                                                                 jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx != NULL) {
        atomic_fetch_add_explicit(&ctx->depthNewVideoSeq, 1, memory_order_release);
        atomic_fetch_add_explicit(&ctx->depthAlignResetSeq, 1, memory_order_release);
        danmakuInvalidatePublishedLayout(ctx);
    }
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeSetDepthPlaybackPaused(
        JNIEnv* env, jobject thiz, jlong handle, jboolean paused) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx != NULL) {
        atomic_store_explicit(&ctx->depthPlaybackPaused, paused ? 1 : 0, memory_order_relaxed);
    }
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeNotifyDepthSeek(
        JNIEnv* env, jobject thiz, jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx != NULL) {
        atomic_fetch_add_explicit(&ctx->depthSeekSeq, 1, memory_order_release);
    }
}

// Updates the actual decoded OES texture dimensions whenever ExoPlayer
// (adaptive HLS/DASH variant switch) or MediaCodec reports a new video size.
JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeSetSourceVideoSize(
        JNIEnv* env, jobject thiz, jlong handle, jint width, jint height) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx != NULL && width > 0 && height > 0) {
        int prevW = atomic_exchange_explicit(&ctx->sourceVideoWidth, width, memory_order_relaxed);
        int prevH = atomic_exchange_explicit(&ctx->sourceVideoHeight, height, memory_order_relaxed);
        if (prevW != width || prevH != height) {
            LOGI("XR source video size updated: %dx%d -> %dx%d", prevW, prevH, width, height);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeSetDepthAlignedPlayback(
        JNIEnv* env, jobject thiz, jlong handle, jboolean playing, jfloat speed,
        jboolean isLive, jfloat contentFps) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return;
    }
    atomic_store_explicit(&ctx->depthAlignedPaused, playing ? 0 : 1, memory_order_relaxed);
    atomic_store_explicit(&ctx->depthAlignedLive, isLive ? 1 : 0, memory_order_relaxed);
    if (isfinite(speed) && speed >= 0.25f && speed <= 4.0f) {
        uint32_t bits = 0;
        memcpy(&bits, &speed, sizeof(bits));
        atomic_store_explicit(&ctx->depthAlignedSpeedBits, bits, memory_order_relaxed);
    }
    if (isfinite(contentFps) && contentFps >= 5.0f && contentFps <= 240.0f) {
        uint32_t bits = 0;
        memcpy(&bits, &contentFps, sizeof(bits));
        atomic_store_explicit(&ctx->depthAlignedFpsBits, bits, memory_order_relaxed);
    }
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeResetDepthAlignment(
        JNIEnv* env, jobject thiz, jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx != NULL) {
        atomic_fetch_add_explicit(&ctx->depthAlignResetSeq, 1, memory_order_release);
    }
}

JNIEXPORT jlong JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeGetAppliedDepthDelayNs(
        JNIEnv* env, jobject thiz, jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return 0;
    }
    return (jlong)atomic_load_explicit(&ctx->depthAlignedAppliedDelayNs, memory_order_acquire);
}

JNIEXPORT jboolean JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeIsDepthAlignedActive(
        JNIEnv* env, jobject thiz, jlong handle) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return JNI_FALSE;
    }
    return atomic_load_explicit(&ctx->depthAlignedActiveFlag, memory_order_acquire) != 0
            ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeNoteDepthInferenceNs(
        JNIEnv* env, jobject thiz, jlong handle, jlong inferNs) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || inferNs <= 0) {
        return;
    }
    atomic_store_explicit(&ctx->depthLastInferNs, (long long)inferNs, memory_order_relaxed);
    atomic_fetch_add_explicit(&ctx->depthInferSeq, 1, memory_order_release);
}

// Render thread: copies the just-latched OES video frame into a free slot of
// the delayed-presentation GL_TEXTURE_2D ring and records its target display
// deadline. Returns ((frameSeq << 8) | ((slot & 0x7F) << 1) | needsDepth), or
// -1 if aligned mode is not active.
static void copyOesIntoAlignSlot(XrCtx* ctx, const float* texMatrix, int slot);

JNIEXPORT jlong JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeAlignIngestFrame(
        JNIEnv* env, jobject thiz, jlong handle, jfloatArray texMatrixArr,
        jlong mediaPtsUs, jlong releaseTimeNs) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || !depthAlignUseRing(&ctx->alignRing) || !ctx->alignRingGlReady) {
        return -1;
    }
    int64_t now = nowNs();
    int64_t anchorNs = now;
    // ExoPlayer queues scheduled SurfaceTexture frames up to ~50 ms ahead of
    // releaseTimeNs; anchoring on releaseTimeNs (clamped safely) removes that
    // delivery jitter and locks presented frames to the exact audio clock.
    if (releaseTimeNs > now && releaseTimeNs - now <= 60000000LL) {
        anchorNs = (int64_t)releaseTimeNs;
    }

    uint64_t seq = 0;
    int needsDepth = 0;
    int slot = depthAlignPushFrame(&ctx->alignRing, (int64_t)mediaPtsUs, anchorNs,
                                   &seq, &needsDepth);
    if (slot < 0 || slot >= ctx->alignRingSlots) {
        return -1;
    }

    float texMatrix[16];
    (*env)->GetFloatArrayRegion(env, texMatrixArr, 0, 16, texMatrix);
    copyOesIntoAlignSlot(ctx, texMatrix, slot);

    ctx->frameProf.curAlignIngestNs += (nowNs() - now);
    int wantLegacyDepth = (ctx->alignRing.degraded && ctx->alignRing.stereoActive) ? 1 : 0;
    return (jlong)((seq << 8) | ((uint64_t)wantLegacyDepth << 7)
            | ((uint64_t)(slot & 0x3F) << 1) | (uint64_t)(needsDepth & 1));
}

// Copies the frame just latched into a ring slot's colour texture.
static void copyOesIntoAlignSlot(XrCtx* ctx, const float* texMatrix, int slot) {
    int gpuSlot = gpuTimerStageBegin(ctx, GPU_STAGE_DEPTH);
    glBindFramebuffer(GL_FRAMEBUFFER, ctx->alignCopyFbo[slot]);
    glViewport(0, 0, ctx->alignRingW, ctx->alignRingH);
    if (ctx->srgbWriteControl) {
        glDisable(GL_FRAMEBUFFER_SRGB_EXT);
    }
    glDisable(GL_BLEND);
    glUseProgram(ctx->copyOesProgram);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, ctx->oesTexture);
    glUniformMatrix4fv(ctx->copyOesTexMatrixUniform, 1, GL_FALSE, texMatrix);
    glUniform1i(ctx->copyOesHdrTransferUniform,
                atomic_load_explicit(&ctx->videoHdrTransfer, memory_order_relaxed));

    glBindBuffer(GL_ARRAY_BUFFER, 0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 16, VERTEX_DATA);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 16, VERTEX_DATA + 2);
    glEnableVertexAttribArray(1);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    gpuTimerStageEnd(ctx, GPU_STAGE_DEPTH, gpuSlot);
}

// ---- Live depth-gated ring (Dreama Host only) ----
// Turned on by nativeInit (liveDepthGated), never by a setter after it: the
// ring's memory is planned in initGl from what nativeInit decided.

// Any thread: out (>= 4 longs) = state (DEPTH_ALIGN_GATED_STATE_*), ring slots,
// ring in use now (0/1), frames the gated rule has presented this session.
JNIEXPORT jboolean JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeGetGatedRingStatus(
        JNIEnv* env, jobject thiz, jlong handle, jlongArray outArr) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || outArr == NULL || (*env)->GetArrayLength(env, outArr) < 4) {
        return JNI_FALSE;
    }
    jlong v[4];
    v[0] = atomic_load_explicit(&ctx->gatedRingState, memory_order_acquire);
    // Written once by initDepthModel on the render thread before the state leaves WAITING
    v[1] = v[0] == DEPTH_ALIGN_GATED_STATE_OFF || v[0] == DEPTH_ALIGN_GATED_STATE_WAITING
            ? 0 : ctx->alignRingSlots;
    v[2] = atomic_load_explicit(&ctx->depthAlignedActiveFlag, memory_order_acquire) ? 1 : 0;
    v[3] = (jlong)atomic_load_explicit(&ctx->gatedRingPresented, memory_order_relaxed);
    (*env)->SetLongArrayRegion(env, outArr, 0, 4, v);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeSetDepthGating(
        JNIEnv* env, jobject thiz, jlong handle, jboolean on) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx != NULL) {
        atomic_store_explicit(&ctx->depthAlignedGatingOn, on ? 1 : 0, memory_order_relaxed);
    }
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeSetDepthHoldBoundNs(
        JNIEnv* env, jobject thiz, jlong handle, jlong holdNs) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx != NULL) {
        atomic_store_explicit(&ctx->depthAlignedHoldBoundNs, (long long)holdNs, memory_order_relaxed);
    }
}

// Render thread, after the latch: pushes the frame into the gated ring with
// whether it carries a Mac depth, and copies it into the slot. Returns
// ((frameSeq << 8) | ((slot & 0x3F) << 1) | needsDepth), or -1 when the ring
// is not in use.
JNIEXPORT jlong JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeAlignIngestGated(
        JNIEnv* env, jobject thiz, jlong handle, jfloatArray texMatrixArr,
        jlong mediaPtsUs, jboolean needsDepth) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || !depthAlignCanIngestGated(&ctx->alignRing)
            || !ctx->alignRingGlReady) {
        return -1;
    }
    int64_t now = nowNs();
    uint64_t seq = 0;
    int slot = depthAlignPushFrameGated(&ctx->alignRing, (int64_t)mediaPtsUs, now,
                                        needsDepth ? 1 : 0, &seq);
    if (slot < 0 || slot >= ctx->alignRingSlots) {
        return -1;
    }
    atomic_store_explicit(&ctx->alignSlotOwnerSeq[slot], seq, memory_order_release);
    // Whatever an earlier frame in this slot left behind is not this frame's
    atomic_store_explicit(&ctx->alignDepthSeq[slot], 0, memory_order_release);

    float texMatrix[16];
    (*env)->GetFloatArrayRegion(env, texMatrixArr, 0, 16, texMatrix);
    copyOesIntoAlignSlot(ctx, texMatrix, slot);
    ctx->frameProf.curAlignIngestNs += (nowNs() - now);
    int nd = ctx->alignRing.slots[slot].needsDepth;
    return (jlong)((seq << 8) | ((uint64_t)(slot & 0x3F) << 1) | (uint64_t)(nd & 1));
}

// Any thread: moves the depth-ready lags (ns, ingest to READY; a dropped depth
// counts as at least the bound) gathered since the last call into out.
JNIEXPORT jint JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeAlignTakeGatedLags(
        JNIEnv* env, jobject thiz, jlong handle, jlongArray outArr) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || outArr == NULL) {
        return 0;
    }
    jsize max = (*env)->GetArrayLength(env, outArr);
    jlong tmp[DEPTH_ALIGN_GATED_LAG_SAMPLES];
    int n;
    gatedShareAcquire(ctx);
    n = ctx->gatedLagShareCount < max ? ctx->gatedLagShareCount : (int)max;
    if (n > DEPTH_ALIGN_GATED_LAG_SAMPLES) n = DEPTH_ALIGN_GATED_LAG_SAMPLES;
    for (int i = 0; i < n; i++) {
        tmp[i] = (jlong)ctx->gatedLagShare[i];
    }
    int rest = ctx->gatedLagShareCount - n;
    if (rest > 0) {
        memmove(&ctx->gatedLagShare[0], &ctx->gatedLagShare[n],
                sizeof(ctx->gatedLagShare[0]) * (size_t)rest);
    }
    ctx->gatedLagShareCount = rest > 0 ? rest : 0;
    gatedShareRelease(ctx);
    if (n > 0) {
        (*env)->SetLongArrayRegion(env, outArr, 0, n, tmp);
    }
    return n;
}

// Any thread: the last finished 5 s window, once. out (>= 11 longs):
// presented, exact, held, fallback, between, forced, hold p50 ms, hold p95 ms,
// mean hold of held frames us, smoothed hold us, hold bound us.
JNIEXPORT jboolean JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeAlignTakeGatedStats(
        JNIEnv* env, jobject thiz, jlong handle, jlongArray outArr) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL || outArr == NULL || (*env)->GetArrayLength(env, outArr) < 11) {
        return JNI_FALSE;
    }
    DepthAlignStats st;
    int64_t ewma = 0, bound = 0;
    int ready;
    gatedShareAcquire(ctx);
    ready = ctx->gatedStatsShareReady;
    if (ready) {
        st = ctx->gatedStatsShare;
        ewma = ctx->gatedStatsShareHoldEwmaNs;
        bound = ctx->gatedStatsShareBoundNs;
        ctx->gatedStatsShareReady = 0;
    }
    gatedShareRelease(ctx);
    if (!ready) {
        return JNI_FALSE;
    }
    jlong v[11];
    v[0] = st.windowPresented;
    v[1] = st.windowExact;
    v[2] = st.windowHeld;
    v[3] = st.windowFallbacks;
    v[4] = st.windowBetween;
    v[5] = st.windowForced;
    v[6] = depthAlignGatedHoldPercentileMs(&st, 50);
    v[7] = depthAlignGatedHoldPercentileMs(&st, 95);
    v[8] = st.windowHeld > 0 ? (jlong)(st.windowHoldNsSum / st.windowHeld / 1000) : 0;
    v[9] = (jlong)(ewma / 1000);
    v[10] = (jlong)(bound / 1000);
    (*env)->SetLongArrayRegion(env, outArr, 0, 11, v);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeAlignMarkDepthSkipped(
        JNIEnv* env, jobject thiz, jlong handle, jint slot, jlong frameSeq) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return;
    }
    if (ctx->alignRing.liveGated) {
        // Given up on for lateness: a lag of at least the bound
        depthAlignMarkDepthSkippedAt(&ctx->alignRing, slot, (uint64_t)frameSeq, nowNs(), 1);
    }
    else {
        depthAlignMarkDepthSkipped(&ctx->alignRing, slot, (uint64_t)frameSeq);
    }
}

// Render thread: a gated frame's own depth will not come at all (the Mac
// dropped it, or the depth is coming from elsewhere for now). Not a lag sample.
JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeAlignMarkGatedDepthGone(
        JNIEnv* env, jobject thiz, jlong handle, jint slot, jlong frameSeq) {
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return;
    }
    depthAlignMarkDepthSkippedAt(&ctx->alignRing, slot, (uint64_t)frameSeq, nowNs(), 0);
}

// Waits, once, for the fence guarding an aligned depth ring slot before sampling.
void waitForAlignDepthSlot(XrCtx* ctx, int slot) {
    if (slot < 0 || slot >= DEPTH_ALIGN_RING_SLOTS) {
        return;
    }
    GLsync fence = ctx->alignDepthFences[slot];
    if (fence != NULL) {
        glWaitSync(fence, 0, GL_TIMEOUT_IGNORED);
        glDeleteSync(fence);
        ctx->alignDepthFences[slot] = NULL;
    }
}

// Waits, once, for the fence guarding the slot the frame loop is about to
// sample, then discards it. Once the wait is in this context's queue every
// later command is ordered behind the stage thread's upload by the queue
// itself, so a second site in the same frame, or the same slot next frame,
// has nothing left to wait for.
void waitForDepthSlot(XrCtx* ctx) {
    GLsync fence = ctx->depthFences[ctx->depthReadIndex];
    if (fence != NULL) {
        glWaitSync(fence, 0, GL_TIMEOUT_IGNORED);
        glDeleteSync(fence);
        ctx->depthFences[ctx->depthReadIndex] = NULL;
    }
}
