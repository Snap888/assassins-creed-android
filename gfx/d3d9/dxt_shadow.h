#pragma once
#include "dxt_decode.h"
#include <memory>
#include <algorithm>
#include <utility>
struct CompressedTexture {
    uint32_t format,width,height,levels,faces;
    std::vector<std::vector<uint8_t>> data;
    std::vector<uint8_t> valid; // compressed shadow is authoritative only after a complete DXT upload
    CompressedTexture(uint32_t format_,uint32_t width_,uint32_t height_,uint32_t levels_,uint32_t faces_)
        :format(format_),width(width_),height(height_),levels(levels_),faces(faces_),data(levels_*faces_),valid(levels_*faces_,0){
        if(!levels||levels>32||!faces||faces>6)throw std::invalid_argument("Invalid compressed texture layout");
        for(uint32_t face=0;face<faces;++face)for(uint32_t level=0;level<levels;++level)
            bytes(face,level).resize(size_t(pitch(level))*((mipHeight(level)+3)/4));
    }
    uint32_t mode()const{return format==0x31545844?1:format==0x32545844?2:format==0x33545844?3:format==0x34545844?4:5;}
    uint32_t blockBytes()const{return mode()==1?8:16;}
    uint32_t mipWidth(uint32_t level)const{return std::max(1u,width>>level);}
    uint32_t mipHeight(uint32_t level)const{return std::max(1u,height>>level);}
    uint32_t pitch(uint32_t level)const{return ((mipWidth(level)+3)/4)*blockBytes();}
    std::vector<uint8_t>& bytes(uint32_t face,uint32_t level){return data.at(face*levels+level);}
    bool isValid(uint32_t face,uint32_t level)const{return valid.at(face*levels+level)!=0;}
    void markValid(uint32_t face,uint32_t level){valid.at(face*levels+level)=1;}
    void invalidate(uint32_t face,uint32_t level){valid.at(face*levels+level)=0;}
    uint32_t validCount()const{return static_cast<uint32_t>(std::count(valid.begin(),valid.end(),uint8_t(1)));}
};
struct CompressedView {std::shared_ptr<CompressedTexture> texture;uint32_t level=0,face=0;};
