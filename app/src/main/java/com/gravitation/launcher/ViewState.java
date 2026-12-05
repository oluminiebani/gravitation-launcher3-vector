package com.gravitation.launcher;

import android.view.View;

final class ViewState {
    final float translationX;
    final float translationY;
    final float rotation;
    final float rotationX;
    final float rotationY;
    final float scaleX;
    final float scaleY;
    final float alpha;
    float velocityX;
    float velocityY;

    ViewState(View view) {
        this.translationX = view.getTranslationX();
        this.translationY = view.getTranslationY();
        this.rotation = view.getRotation();
        this.rotationX = view.getRotationX();
        this.rotationY = view.getRotationY();
        this.scaleX = view.getScaleX();
        this.scaleY = view.getScaleY();
        this.alpha = view.getAlpha();
        this.velocityX = 0f;
        this.velocityY = 0f;
    }
}
