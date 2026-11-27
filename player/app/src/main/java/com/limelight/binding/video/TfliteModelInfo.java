package com.limelight.binding.video;

import android.content.Context;
import android.content.res.AssetFileDescriptor;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;

/**
 * Lightweight, zero-dependency reader for a TFLite FlatBuffer's primary input
 * and output tensor shapes (subgraph 0). Used before native GL staging is
 * allocated so any bundled model asset — including A/B-tested resolutions —
 * drives the depth map dimensions directly from its tensor shape rather than
 * hardcoded constants.
 */
final class TfliteModelInfo {

    // FlatBuffer file identifier at bytes 4..7 of every TFLite v3 model.
    private static final byte[] TFL3_MAGIC = new byte[] { 'T', 'F', 'L', '3' };

    // Field indices in the official TFLite schema (schema.fbs):
    //   Model:    0=version, 1=operator_codes, 2=subgraphs
    //   SubGraph: 0=tensors, 1=inputs, 2=outputs
    //   Tensor:   0=shape
    private static final int MODEL_FIELD_SUBGRAPHS = 2;
    private static final int SUBGRAPH_FIELD_TENSORS = 0;
    private static final int SUBGRAPH_FIELD_INPUTS = 1;
    private static final int SUBGRAPH_FIELD_OUTPUTS = 2;
    private static final int TENSOR_FIELD_SHAPE = 0;

    final int[] inputShape;
    final int[] outputShape;

    TfliteModelInfo(int[] inputShape, int[] outputShape) {
        this.inputShape = inputShape;
        this.outputShape = outputShape;
    }

    /**
     * Returns the RGB image dimensions (width x height) if the input tensor is
     * {@code [1, H, W, 3]} and the output tensor holds one value per pixel at the
     * same {@code WxH}; null otherwise.
     */
    DepthSize depthSize() {
        if (inputShape == null || inputShape.length != 4
                || inputShape[0] != 1 || inputShape[3] != 3
                || inputShape[1] <= 0 || inputShape[2] <= 0) {
            return null;
        }
        DepthSize size = new DepthSize(inputShape[2], inputShape[1]);
        if (!MidasDepthSource.outputFits(outputShape, size)) {
            return null;
        }
        return size;
    }

    /** Reads the model's tensor shapes from an APK asset, or null if unreadable/invalid. */
    static TfliteModelInfo fromAsset(Context context, String asset) {
        if (context == null || asset == null || asset.isEmpty()) {
            return null;
        }
        try (AssetFileDescriptor fd = context.getAssets().openFd(asset);
             FileInputStream stream = new FileInputStream(fd.getFileDescriptor())) {
            MappedByteBuffer buf = stream.getChannel().map(
                    FileChannel.MapMode.READ_ONLY,
                    fd.getStartOffset(),
                    fd.getDeclaredLength());
            return parse(buf);
        }
        catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Parses subgraph 0's first input and first output tensor shapes from a
     * TFLite FlatBuffer. Fully bounds-checked; returns null on corrupt or
     * unexpected data rather than throwing.
     */
    static TfliteModelInfo parse(ByteBuffer raw) {
        if (raw == null || raw.capacity() < 16) {
            return null;
        }
        ByteBuffer buf = raw.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int limit = buf.capacity();
        for (int i = 0; i < TFL3_MAGIC.length; i++) {
            if (buf.get(4 + i) != TFL3_MAGIC[i]) {
                return null;
            }
        }
        int root = readUOffset(buf, 0, limit);
        if (root < 0) {
            return null;
        }

        Vec subgraphs = readVector(buf, root, MODEL_FIELD_SUBGRAPHS, limit);
        if (subgraphs == null || subgraphs.length < 1) {
            return null;
        }
        int sg0 = indirect(buf, subgraphs.dataPos, limit);
        if (sg0 < 0) {
            return null;
        }

        Vec tensors = readVector(buf, sg0, SUBGRAPH_FIELD_TENSORS, limit);
        Vec inputs = readVector(buf, sg0, SUBGRAPH_FIELD_INPUTS, limit);
        Vec outputs = readVector(buf, sg0, SUBGRAPH_FIELD_OUTPUTS, limit);
        if (tensors == null || inputs == null || outputs == null
                || tensors.length < 1 || inputs.length < 1 || outputs.length < 1) {
            return null;
        }

        int inputIdx = readInt32(buf, inputs.dataPos, limit);
        int outputIdx = readInt32(buf, outputs.dataPos, limit);
        int[] inShape = readTensorShape(buf, tensors, inputIdx, limit);
        int[] outShape = readTensorShape(buf, tensors, outputIdx, limit);
        if (inShape == null || outShape == null) {
            return null;
        }
        return new TfliteModelInfo(inShape, outShape);
    }

    private static int[] readTensorShape(ByteBuffer buf, Vec tensors, int index, int limit) {
        if (index < 0 || index >= tensors.length) {
            return null;
        }
        long entryPosLong = (long) tensors.dataPos + (long) index * 4L;
        if (entryPosLong < 0 || entryPosLong + 4 > limit) {
            return null;
        }
        int tensorPos = indirect(buf, (int) entryPosLong, limit);
        if (tensorPos < 0) {
            return null;
        }
        Vec shapeVec = readVector(buf, tensorPos, TENSOR_FIELD_SHAPE, limit);
        if (shapeVec == null || shapeVec.length < 1 || shapeVec.length > 8) {
            return null;
        }
        long bytes = (long) shapeVec.length * 4L;
        if ((long) shapeVec.dataPos + bytes > limit) {
            return null;
        }
        int[] dims = new int[shapeVec.length];
        for (int i = 0; i < shapeVec.length; i++) {
            dims[i] = buf.getInt(shapeVec.dataPos + i * 4);
        }
        return dims;
    }

    private static final class Vec {
        final int dataPos;
        final int length;

        Vec(int dataPos, int length) {
            this.dataPos = dataPos;
            this.length = length;
        }
    }

    private static Vec readVector(ByteBuffer buf, int tablePos, int fieldIdx, int limit) {
        int fieldOff = readFieldOffset(buf, tablePos, fieldIdx, limit);
        if (fieldOff <= 0) {
            return null;
        }
        int vecPos = indirect(buf, tablePos + fieldOff, limit);
        if (vecPos < 0 || vecPos + 4 > limit) {
            return null;
        }
        int len = buf.getInt(vecPos);
        if (len < 0) {
            return null;
        }
        int dataPos = vecPos + 4;
        if (dataPos < 0 || dataPos > limit) {
            return null;
        }
        return new Vec(dataPos, len);
    }

    private static int readFieldOffset(ByteBuffer buf, int tablePos, int fieldIdx, int limit) {
        if (tablePos < 0 || tablePos + 4 > limit) {
            return -1;
        }
        int soffset = buf.getInt(tablePos);
        long vtableLong = (long) tablePos - (long) soffset;
        if (vtableLong < 0 || vtableLong + 4 > limit) {
            return -1;
        }
        int vtablePos = (int) vtableLong;
        int vtableLen = buf.getShort(vtablePos) & 0xFFFF;
        int slot = 4 + fieldIdx * 2;
        if (slot + 2 > vtableLen || vtablePos + slot + 2 > limit) {
            return 0;
        }
        return buf.getShort(vtablePos + slot) & 0xFFFF;
    }

    private static int indirect(ByteBuffer buf, int pos, int limit) {
        if (pos < 0 || pos + 4 > limit) {
            return -1;
        }
        int rel = buf.getInt(pos);
        if (rel < 0) {
            return -1;
        }
        long target = (long) pos + (long) rel;
        return (target >= 0 && target + 4 <= limit) ? (int) target : -1;
    }

    private static int readUOffset(ByteBuffer buf, int pos, int limit) {
        if (pos < 0 || pos + 4 > limit) {
            return -1;
        }
        int off = buf.getInt(pos);
        return (off >= 0 && off + 4 <= limit) ? off : -1;
    }

    private static int readInt32(ByteBuffer buf, int pos, int limit) {
        if (pos < 0 || pos + 4 > limit) {
            return -1;
        }
        return buf.getInt(pos);
    }

    @Override
    public String toString() {
        return "TfliteModelInfo{in=" + Arrays.toString(inputShape)
                + ", out=" + Arrays.toString(outputShape) + "}";
    }
}
