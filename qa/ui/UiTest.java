package com.dubbo.cast;

public class UiTest {
    public static void main(String[] args) {
        for (int i = 0; i < 16; i++) {
            assert CastUiPolicy.tick((i&1)!=0, (i&2)!=0, (i&4)!=0, (i&8)!=0) == (i == 15);
        }
        assert !CastUiPolicy.seekable(true, 90000);
        assert !CastUiPolicy.seekable(false, 0);
        assert CastUiPolicy.seekable(false, 90000);
        assert CastUiPolicy.step(7000, -1, 90000) == 2000;
        assert CastUiPolicy.step(7000, 1, 90000) == 12000;
        assert CastUiPolicy.step(3000, -1, 90000) == 0;
        assert CastUiPolicy.step(89000, 1, 90000) <= 90000;
        for (int w : new int[]{1, 8, 300, 1728}) {
            float r = CastUiPolicy.radius(w, 24);
            assert r > 0 && r <= 12;
            for (float fraction : new float[]{-1,0,0.01f,0.5f,0.99f,1,2}) {
                float x = CastUiPolicy.thumbX(w, r, fraction);
                assert x >= r && x <= w-r;
                if (fraction == .5f) assert Math.abs(x-w*.5f)<.001f;
            }
        }
        System.out.println("UI ticker, live/VOD, seek and thumb bounds passed");
    }
}
