package ch.plum.acrecomp;

interface IShizukuGpuService {
    int readGpuUtilization();
    void destroy() = 16777114;
}
