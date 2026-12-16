package net.prason.xaeronav.pathfinding.navgraph;

import java.util.Arrays;

/**
 * 距離を一定幅のバケットに切った優先度付きキュー（Dial法）。バケットの中は積んだ逆順に出す。
 *
 * <p>幅を辺の値段の最小値以下にすれば、あるバケットから緩和した先は必ず後ろのバケットへ積まれるので、
 * バケットを前から空にしていくだけでDijkstraの確定順になる。二分ヒープより1回の出し入れが軽い。
 *
 * <p>バケットは{@link #BLOCK}個ずつの塊を前の塊へつないだスタックで持つ。要素ごとにつなぐより、積むのも出すのも
 * 続いた所への読み書きで済む。
 */
final class BucketQueue {

    private static final int BLOCK = 32;

    /** バケットごとの、積んでいる途中の塊。空なら-1。 */
    private int[] head = new int[0];
    private int[] items = new int[BLOCK * 128];
    /** 塊ごとの、積んである数。 */
    private int[] count = new int[128];
    /** 塊ごとの、同じバケットの1つ前の塊（空いた塊では次の空いた塊）。無ければ-1。 */
    private int[] previous = new int[128];
    /** 一度でも使った塊の数。 */
    private int blocks;
    /** 空いた塊をつないだ先頭。空なら-1。 */
    private int free = -1;
    /** {@link #head}のうち使っている範囲。 */
    private int buckets;

    /**
     * @param items 同時に積まれている数の見込み。足りなければ伸ばす
     */
    void clear(int bucketCount, int items) {
        int wanted = (items + BLOCK - 1) / BLOCK;
        if (count.length < wanted) {
            this.items = new int[wanted * BLOCK];
            count = new int[wanted];
            previous = new int[wanted];
        }
        if (head.length < bucketCount) {
            head = new int[bucketCount + bucketCount / 4];
        }
        Arrays.fill(head, 0, Math.max(buckets, bucketCount), -1);
        buckets = bucketCount;
        blocks = 0;
        free = -1;
    }

    void push(int bucket, int item) {
        if (bucket >= buckets) {
            if (bucket >= head.length) {
                head = Arrays.copyOf(head, Math.max(bucket + 1, head.length * 2));
            }
            Arrays.fill(head, buckets, bucket + 1, -1);
            buckets = bucket + 1;
        }
        int block = head[bucket];
        if (block < 0 || count[block] == BLOCK) {
            int fresh = free;
            if (fresh >= 0) {
                free = previous[fresh];
            } else {
                if (blocks == count.length) {
                    int grown = blocks + blocks / 4 + 1;
                    items = Arrays.copyOf(items, grown * BLOCK);
                    count = Arrays.copyOf(count, grown);
                    previous = Arrays.copyOf(previous, grown);
                }
                fresh = blocks++;
            }
            previous[fresh] = block;
            count[fresh] = 0;
            head[bucket] = fresh;
            block = fresh;
        }
        items[block * BLOCK + count[block]++] = item;
    }

    /** @return バケットが空なら-1 */
    int pop(int bucket) {
        int block = head[bucket];
        if (block < 0) {
            return -1;
        }
        int item = items[block * BLOCK + --count[block]];
        if (count[block] == 0) {
            head[bucket] = previous[block];
            previous[block] = free;
            free = block;
        }
        return item;
    }

    /** @return {@code from}以降で最初の空でないバケット。無ければ-1 */
    int nextNonEmpty(int from) {
        for (int b = from; b < buckets; b++) {
            if (head[b] >= 0) {
                return b;
            }
        }
        return -1;
    }

    long bytes() {
        return 4L * head.length + 4L * items.length + 8L * count.length;
    }
}
