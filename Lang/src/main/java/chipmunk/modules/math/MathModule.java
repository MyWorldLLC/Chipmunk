/*
 * Copyright (C) 2020 MyWorld, LLC
 * All rights reserved.
 *
 * This file is part of Chipmunk.
 *
 * Chipmunk is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Chipmunk is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Chipmunk.  If not, see <https://www.gnu.org/licenses/>.
 */

package chipmunk.modules.math;

import chipmunk.runtime.ChipmunkModule;
import chipmunk.vm.invoke.AllowChipmunkLinkage;

@AllowChipmunkLinkage
public class MathModule implements ChipmunkModule {

    public static final String MODULE_NAME = "chipmunk.math";

    public static final double PI = java.lang.Math.PI;
    public static final double E = java.lang.Math.E;

    public double abs(double value){
        return java.lang.Math.abs(value);
    }
    
    public double acos(double value){
        return java.lang.Math.acos(value);
    }

    public double asin(double value){
        return java.lang.Math.asin(value);
    }

    public double atan(double value){
        return java.lang.Math.atan(value);
    }

    public double atan2(double a, double b){
        return java.lang.Math.atan2(a, b);
    }

    public double cbrt(double value){
        return java.lang.Math.cbrt(value);
    }

    public double ceil(double value){
        return java.lang.Math.ceil(value);
    }

    public double cos(double value){
        return java.lang.Math.cos(value);
    }

    public double cosh(double value){
        return java.lang.Math.cosh(value);
    }

    public double exp(double value){
        return java.lang.Math.exp(value);
    }

    public double floor(double value){
        return java.lang.Math.floor(value);
    }

    public double log(double value){
        return java.lang.Math.log(value);
    }

    public double log10(double value){
        return java.lang.Math.log10(value);
    }

    public double max(double a, double b){
        return java.lang.Math.max(a, b);
    }

    public double min(double a, double b){
        return java.lang.Math.min(a, b);
    }

    public double pow(double base, double exp){
        return java.lang.Math.pow(base, exp);
    }

    public double random(){
        return java.lang.Math.random();
    }

    public double round(double value){
        return java.lang.Math.round(value);
    }

    public double signum(double value){
        return java.lang.Math.signum(value);
    }

    public double sin(double value){
        return java.lang.Math.sin(value);
    }

    public double sinh(double value){
        return java.lang.Math.sinh(value);
    }

    public double sqrt(double value){
        return java.lang.Math.sqrt(value);
    }

    public double tan(double value){
        return java.lang.Math.tan(value);
    }

    public double tanh(double value){
        return java.lang.Math.tanh(value);
    }

    public double degrees(double rad){
        return java.lang.Math.toDegrees(rad);
    }

    public double radians(double deg){
        return java.lang.Math.toRadians(deg);
    }

    @Override
    public String getName(){
        return MODULE_NAME;
    }

}
