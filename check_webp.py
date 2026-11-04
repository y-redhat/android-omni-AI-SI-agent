from PIL import Image
path='g:/androidllm/app/src/main/assets/squat_fixed.webp'
im=Image.open(path)
d=0
for i in range(im.n_frames):
    im.seek(i)
    d+=im.info.get('duration',0)
print('squat_fixed frames', im.n_frames, 'total ms', d)
path2='g:/androidllm/app/src/main/assets/squat_pingpong.webp'
im2=Image.open(path2)
d2=0
for i in range(im2.n_frames):
    im2.seek(i)
    d2+=im2.info.get('duration',0)
print('squat_pingpong frames', im2.n_frames, 'total ms', d2)
path3='g:/androidllm/app/src/main/assets/idle_fixed.webp'
im3=Image.open(path3)
d3=0
for i in range(im3.n_frames):
    im3.seek(i)
    d3+=im3.info.get('duration',0)
print('idle_fixed frames', im3.n_frames, 'total ms', d3)
path4='g:/androidllm/app/src/main/assets/walk_fixed.webp'
im4=Image.open(path4)
d4=0
for i in range(im4.n_frames):
    im4.seek(i)
    d4+=im4.info.get('duration',0)
print('walk_fixed frames', im4.n_frames, 'total ms', d4)