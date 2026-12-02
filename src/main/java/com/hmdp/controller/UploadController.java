package com.hmdp.controller;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import com.hmdp.common.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("upload")
public class UploadController {

    @Value("${hmdp.upload-dir}")
    private String imageUploadDir;

    @PostMapping("blog")
    public Result uploadImage(@RequestParam("file") MultipartFile image) {
        try {
            // 获取原始文件名称
            String originalFilename = image.getOriginalFilename();
            // 生成新文件名
            String fileName = createNewFileName(originalFilename);
            // 保存文件
            image.transferTo(new File(imageUploadDir, fileName));
            // 返回结果
            log.debug("文件上传成功，{}", fileName);
            return Result.ok(fileName);
        } catch (IOException e) {
            throw new RuntimeException("文件上传失败", e);
        }
    }

    /**
     * 删除探店笔记的图片
     * 前端传的是 /imgs/blogs/... 形式的静态资源路径，删掉 /imgs 前缀后拼到上传目录下；
     * 用规范路径校验必须落在上传目录的 /blogs/ 子目录内，防止 ../ 或绝对路径穿越删除其他文件
     */
    @DeleteMapping("/blog/delete")
    public Result deleteBlogImg(@RequestParam("name") String filename) {
        String relative = StrUtil.removePrefix(filename, "/imgs");
        if (!relative.startsWith("/blogs/")) {
            return Result.fail("错误的文件名称");
        }
        try {
            File root = new File(imageUploadDir).getCanonicalFile();
            // 去掉开头的 /，拼成上传目录下的相对路径
            File file = new File(root, relative.substring(1)).getCanonicalFile();
            if (!file.toPath().startsWith(root.toPath()) || !file.isFile()) {
                return Result.fail("错误的文件名称");
            }
            if (!FileUtil.del(file)) {
                return Result.fail("删除失败");
            }
            return Result.ok();
        } catch (IOException e) {
            throw new RuntimeException("文件删除失败", e);
        }
    }

    private String createNewFileName(String originalFilename) {
        // 获取后缀
        String suffix = StrUtil.subAfter(originalFilename, ".", true);
        // 生成目录
        String name = UUID.randomUUID().toString();
        int hash = name.hashCode();
        int d1 = hash & 0xF;
        int d2 = (hash >> 4) & 0xF;
        // 判断目录是否存在
        File dir = new File(imageUploadDir, StrUtil.format("/blogs/{}/{}", d1, d2));
        if (!dir.exists()) {
            dir.mkdirs();
        }
        // 生成文件名
        return StrUtil.format("/blogs/{}/{}/{}.{}", d1, d2, name, suffix);
    }
}
